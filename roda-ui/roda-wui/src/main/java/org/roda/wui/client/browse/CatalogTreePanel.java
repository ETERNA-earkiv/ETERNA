/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE file at the root of the source
 * tree and available online at
 *
 * https://github.com/ETERNA-earkiv/ETERNA
 */
package org.roda.wui.client.browse;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.roda.core.data.common.RodaConstants;
import org.roda.core.data.v2.index.FindRequest;
import org.roda.core.data.v2.index.filter.EmptyKeyFilterParameter;
import org.roda.core.data.v2.index.filter.Filter;
import org.roda.core.data.v2.index.filter.OneOfManyFilterParameter;
import org.roda.core.data.v2.index.sort.SortParameter;
import org.roda.core.data.v2.index.sort.Sorter;
import org.roda.core.data.v2.index.sublist.Sublist;
import org.roda.core.data.v2.ip.IndexedAIP;
import org.roda.wui.client.common.utils.PagedAipFinder;
import org.roda.wui.client.common.utils.TreeLevelFilter;
import org.roda.wui.client.services.Services;

import org.roda.wui.common.client.ClientLogger;

import com.google.gwt.core.client.GWT;
import com.google.gwt.event.dom.client.KeyUpEvent;
import com.google.gwt.event.dom.client.KeyUpHandler;
import com.google.gwt.i18n.client.LocaleInfo;
import com.google.gwt.uibinder.client.UiBinder;
import com.google.gwt.uibinder.client.UiField;
import com.google.gwt.event.logical.shared.ResizeEvent;
import com.google.gwt.event.logical.shared.ResizeHandler;
import com.google.gwt.user.client.Timer;
import com.google.gwt.user.client.Window;
import com.google.gwt.user.client.ui.Anchor;
import com.google.gwt.user.client.ui.Button;
import com.google.gwt.user.client.ui.Composite;
import com.google.gwt.user.client.ui.FlowPanel;
import com.google.gwt.user.client.ui.TextBox;
import com.google.gwt.user.client.ui.Widget;

import config.i18n.client.ClientMessages;

public class CatalogTreePanel extends Composite {

  private static final ClientLogger LOGGER = new ClientLogger(CatalogTreePanel.class.getName());
  private static final ClientMessages messages = GWT.create(ClientMessages.class);
  private static final MyUiBinder uiBinder = GWT.create(MyUiBinder.class);
  /** Maximum number of root nodes to load in the catalog tree. */
  private static final int TREE_MAX_CHILDREN = 10_000;
  /** Maximum number of AIPs scanned when looking for AIPs under inaccessible top nodes. */
  private static final int TREE_MAX_DESCENDANT_SCAN = 100_000;

  private static final String ICON_COLLAPSE = "<i class='fas fa-angle-double-left'></i>";
  private static final String ICON_EXPAND = "<i class='fas fa-angle-double-right'></i>";
  private static final int RESPONSIVE_COLLAPSE_WIDTH = 1100;

  private boolean isCollapsed = false;
  private boolean responsiveCollapsed = false;

  interface MyUiBinder extends UiBinder<Widget, CatalogTreePanel> {}

  @UiField
  FlowPanel treeBody;

  @UiField
  TextBox filterInput;

  @UiField
  Button collapseToggle;

  @UiField
  Button expandButton;

  @UiField
  Anchor headerTitle;

  private static CatalogTreePanel instance = null;

  public static CatalogTreePanel getInstance() {
    if (instance == null) {
      instance = new CatalogTreePanel();
    }
    return instance;
  }

  private final Map<String, CatalogTreeNode> rootNodes = new HashMap<>();
  private CatalogTreeNode selectedNode = null;
  private boolean rootsLoaded = false;
  private boolean rootsLoading = false;
  private int loadGeneration = 0;
  private int revealGeneration = 0;
  private String pendingRevealAipId = null;

  public CatalogTreePanel() {
    initWidget(uiBinder.createAndBindUi(this));
    filterInput.getElement().setAttribute("placeholder", messages.catalogTreeFilterPlaceholder());
    filterInput.addKeyUpHandler(new KeyUpHandler() {
      @Override
      public void onKeyUp(KeyUpEvent event) {
        onFilterChanged(event);
      }
    });

    collapseToggle.setHTML(ICON_COLLAPSE);
    collapseToggle.setTitle(messages.catalogTreeCollapse());
    collapseToggle.getElement().setAttribute("aria-label", messages.catalogTreeCollapse());
    collapseToggle.getElement().setAttribute("aria-expanded", "true");
    collapseToggle.addClickHandler(e -> {
      e.stopPropagation();
      responsiveCollapsed = false;
      setCollapsed(true);
    });

    expandButton.setHTML(ICON_EXPAND);
    expandButton.setTitle(messages.catalogTreeExpand());
    expandButton.getElement().setAttribute("aria-label", messages.catalogTreeExpand());
    expandButton.getElement().setAttribute("aria-expanded", "false");
    expandButton.addClickHandler(e -> {
      responsiveCollapsed = false;
      setCollapsed(false);
    });

    headerTitle.setTitle(messages.catalogTreeTitle());
    headerTitle.setHref(org.roda.wui.common.client.tools.HistoryUtils.createHistoryHashLink(BrowseTop.RESOLVER));

    Window.addResizeHandler(event -> handleViewportResize(event.getWidth()));
    handleViewportResize(Window.getClientWidth());

    loadRootNodes();
  }

  private void setCollapsed(boolean collapse) {
    isCollapsed = collapse;
    addStyleName("animatingCollapse");
    if (collapse) {
      addStyleName("collapsed");
      getElement().getStyle().clearWidth();
    } else {
      removeStyleName("collapsed");
    }
    collapseToggle.getElement().setAttribute("aria-expanded", collapse ? "false" : "true");
    expandButton.getElement().setAttribute("aria-expanded", collapse ? "false" : "true");
    new Timer() {
      @Override
      public void run() {
        removeStyleName("animatingCollapse");
      }
    }.schedule(220);
  }

  private void handleViewportResize(int clientWidth) {
    if (clientWidth < RESPONSIVE_COLLAPSE_WIDTH && !isCollapsed) {
      responsiveCollapsed = true;
      setCollapsed(true);
    } else if (clientWidth >= RESPONSIVE_COLLAPSE_WIDTH && responsiveCollapsed) {
      responsiveCollapsed = false;
      setCollapsed(false);
    }
  }

  private void onFilterChanged(KeyUpEvent event) {
    String query = filterInput.getText().trim().toLowerCase();
    for (CatalogTreeNode node : rootNodes.values()) {
      applyFilter(node, query);
    }
  }

  private boolean applyFilter(CatalogTreeNode node, String query) {
    boolean childMatches = false;
    for (CatalogTreeNode child : node.getChildNodes().values()) {
      if (applyFilter(child, query)) childMatches = true;
    }
    if (node.isGhostNode()) {
      node.setVisible(query.isEmpty() || childMatches);
      return query.isEmpty() || childMatches;
    }
    boolean selfMatches = query.isEmpty() || (node.getTitle() != null && node.getTitle().toLowerCase().contains(query));
    node.setVisible(selfMatches || childMatches);
    return selfMatches || childMatches;
  }

  private void loadRootNodes() {
    loadGeneration++;
    clearSelection();
    treeBody.clear();
    rootNodes.clear();
    rootsLoaded = false;
    rootsLoading = true;
    FindRequest findRequest = new FindRequest.FindRequestBuilder(
      TreeLevelFilter.apply(new Filter(new EmptyKeyFilterParameter(RodaConstants.AIP_PARENT_ID))),
      true)
      .withSorter(new Sorter(new SortParameter(RodaConstants.AIP_TITLE_SORT, false)))
      .withSublist(new Sublist(0, TREE_MAX_CHILDREN))
      .build();

    Services service = new Services(messages.catalogTreeReasonListRoots(), "get");
    service.rodaEntityRestService(
      s -> s.find(findRequest, LocaleInfo.getCurrentLocale().getLocaleName()),
      IndexedAIP.class)
      .whenComplete((result, error) -> {
        rootsLoading = false;
        if (error != null) {
          LOGGER.error("Failed to load catalog tree root nodes", error);
          showRootLoadError();
          return;
        }
        if (result.getResults().isEmpty()) {
          loadFallbackGhostTree();
          return;
        }
        final int myGeneration = loadGeneration;
        Set<String> accessibleRootIds = new HashSet<>();
        for (IndexedAIP aip : result.getResults()) {
          CatalogTreeNode node = new CatalogTreeNode(aip.getId(), aip.getTitle(), aip.getLevel(), 0);
          rootNodes.put(aip.getId(), node);
          treeBody.add(node);
          accessibleRootIds.add(aip.getId());
        }
        // Stay in loading state until supplementary ghost-root check completes.
        rootsLoading = true;
        loadSupplementaryGhostRoots(accessibleRootIds, myGeneration);
      });
  }

  /**
   * Körs efter att loadRootNodes() hittat tillgängliga toppnoder.
   * Söker tillgängliga AIP:er vars rot-förfader INTE finns bland de tillgängliga toppnoderna
   * och bygger ghost-kedjor för dessa så att de syns i trädet.
   * AIP:erna hämtas sidvis (se {@link PagedAipFinder}); förfäderna slås upp i batchar.
   */
  private void loadSupplementaryGhostRoots(Set<String> accessibleRootIds, int myGeneration) {
    Filter filter = new Filter();
    PagedAipFinder.excludeDescendantsOf(filter, accessibleRootIds);
    final Filter treeFilter = TreeLevelFilter.apply(filter);
    final Services service = new Services(messages.catalogTreeReasonListRoots(), "get");
    // Sidindela så att AIP:er under tillgängliga toppnoder, som kastas, inte kan fylla svaret
    // innan AIP:er under otillgängliga toppnoder har hämtats.
    PagedAipFinder.collect(sublist -> {
      FindRequest findRequest = new FindRequest.FindRequestBuilder(treeFilter, true)
        .withSorter(new Sorter(new SortParameter(RodaConstants.AIP_TITLE_SORT, false)))
        .withSublist(sublist)
        .build();
      return service.rodaEntityRestService(
        s -> s.find(findRequest, LocaleInfo.getCurrentLocale().getLocaleName()),
        IndexedAIP.class);
    }, TREE_MAX_CHILDREN, aip -> needsGhostRoot(aip, accessibleRootIds), TREE_MAX_CHILDREN,
      TREE_MAX_DESCENDANT_SCAN)
      .whenComplete((found, error) -> {
        if (myGeneration != loadGeneration) return;
        if (error != null) {
          LOGGER.warn("Supplementary ghost-root query failed; tree may be incomplete: " + error.getMessage());
          finalizeFallbackTree(new ArrayList<>(), myGeneration);
          return;
        }
        if (found.isTruncated()) {
          LOGGER.warn("Supplementary ghost-root lookup capped; some accessible objects may not be shown");
        }
        final boolean truncated = found.isTruncated();
        final List<IndexedAIP> needsGhostRoot = new ArrayList<>(found.getAips());

        if (needsGhostRoot.isEmpty()) {
          finalizeFallbackTree(new ArrayList<>(), myGeneration);
          return;
        }

        // Bygg resolvedAncestors: börja med de hämtade AIP:erna; tillgängliga mellannivåer
        // under en otillgänglig toppnod finns bland dem
        final Map<String, IndexedAIP> resolvedAncestors = new HashMap<>();
        for (IndexedAIP aip : needsGhostRoot) {
          resolvedAncestors.put(aip.getId(), aip);
        }

        // Samla förfäder-ID:n som ännu inte är kända
        Set<String> ancestorIdsToResolve = new LinkedHashSet<>();
        for (IndexedAIP aip : needsGhostRoot) {
          if (aip.getAncestors() != null) {
            for (String ancId : aip.getAncestors()) {
              if (!resolvedAncestors.containsKey(ancId)) {
                ancestorIdsToResolve.add(ancId);
              }
            }
          }
        }

        if (ancestorIdsToResolve.isEmpty()) {
          buildAndMergeGhostRoots(needsGhostRoot, resolvedAncestors, truncated, myGeneration);
          return;
        }

        // Slå upp okända förfäder i batchar (#643)
        resolveAncestors(ancestorIdsToResolve).whenComplete((resolvedBatch, err) -> {
          if (myGeneration != loadGeneration) return;
          if (err != null) {
            // Tekniskt fel, inte behörighetsbrist: rita inte förfäderna som "Åtkomst saknas"
            LOGGER.error("Could not resolve ghost-root ancestors; supplementary roots not shown", err);
            finalizeFallbackTree(new ArrayList<>(), myGeneration);
            FlowPanel errorPanel = new FlowPanel();
            errorPanel.addStyleName("catalogTreeNodeError");
            errorPanel.add(new com.google.gwt.user.client.ui.Label(messages.catalogTreeLoadError()));
            com.google.gwt.user.client.ui.Anchor retry =
              new com.google.gwt.user.client.ui.Anchor(messages.catalogTreeRetry());
            retry.addClickHandler(event -> loadRootNodes());
            errorPanel.add(retry);
            treeBody.add(errorPanel);
            return;
          }
          resolvedAncestors.putAll(resolvedBatch);
          buildAndMergeGhostRoots(needsGhostRoot, resolvedAncestors, truncated, myGeneration);
        });
      });
  }

  /** Visar felmeddelande med "försök igen" i stället för trädet. */
  /**
   * Om {@code aip} ligger under en toppnod som inte är tillgänglig. Toppnoder själva och AIP:er
   * under tillgängliga toppnoder hanteras redan av loadRootNodes().
   */
  private static boolean needsGhostRoot(IndexedAIP aip, Set<String> accessibleRootIds) {
    List<String> ancestors = aip.getAncestors();
    if (ancestors == null || ancestors.isEmpty()) {
      return false;
    }
    // ancestors är bottom-to-top: sista elementet är yttersta förfadern (roten)
    return !accessibleRootIds.contains(ancestors.get(ancestors.size() - 1));
  }

  private void showRootLoadError() {
    treeBody.clear();
    FlowPanel errorPanel = new FlowPanel();
    errorPanel.addStyleName("catalogTreeNodeError");
    errorPanel.add(new com.google.gwt.user.client.ui.Label(messages.catalogTreeLoadError()));
    com.google.gwt.user.client.ui.Anchor retry = new com.google.gwt.user.client.ui.Anchor(messages.catalogTreeRetry());
    retry.addClickHandler(event -> loadRootNodes());
    errorPanel.add(retry);
    treeBody.add(errorPanel);
  }

  /**
   * Slår upp AIP:er för förfäder-ID:n i batchar. Solr tillåter max 1024 OR-led
   * per fråga; ett enda anrop för alla ID:n sprack och gjorde att alla
   * mellannivåer ritades som spöknoder (#643).
   */
  private CompletableFuture<Map<String, IndexedAIP>> resolveAncestors(Set<String> ancestorIds) {
    Services service = new Services(messages.catalogTreeReasonGetAncestors(), "get");
    return AncestorBatchResolver.resolve(ancestorIds, batch -> {
      FindRequest ancestorRequest = new FindRequest.FindRequestBuilder(
        new Filter(new OneOfManyFilterParameter(RodaConstants.INDEX_UUID, batch)),
        false)
        .withSublist(new Sublist(0, batch.size()))
        .build();
      return service.rodaEntityRestService(
        s -> s.find(ancestorRequest, LocaleInfo.getCurrentLocale().getLocaleName()),
        IndexedAIP.class);
    });
  }

  private void buildAndMergeGhostRoots(List<IndexedAIP> aips,
      Map<String, IndexedAIP> resolvedAncestors, boolean truncated, int expectedGeneration) {
    Map<String, CatalogTreeNode> nodeMap = new LinkedHashMap<>();
    List<CatalogTreeNode> newRoots = new ArrayList<>();
    for (IndexedAIP aip : aips) {
      List<String> ancestorIds = aip.getAncestors() != null
        ? new ArrayList<>(aip.getAncestors())
        : new ArrayList<>();
      Collections.reverse(ancestorIds);
      insertChain(ancestorIds, aip, resolvedAncestors, nodeMap, newRoots);
    }
    if (truncated) {
      CatalogTreeNode.collapseIncompleteBranches(nodeMap.values());
    }
    finalizeFallbackTree(newRoots, expectedGeneration);
  }

  private void loadFallbackGhostTree() {
    final int myGeneration = loadGeneration;
    rootsLoading = true;
    FindRequest findRequest = new FindRequest.FindRequestBuilder(
      TreeLevelFilter.apply(new Filter()),
      true)
      .withSorter(new Sorter(new SortParameter(RodaConstants.AIP_TITLE_SORT, false)))
      .withSublist(new Sublist(0, TREE_MAX_CHILDREN))
      .build();

    Services service = new Services(messages.catalogTreeReasonListRoots(), "get");
    service.rodaEntityRestService(
      s -> s.find(findRequest, LocaleInfo.getCurrentLocale().getLocaleName()),
      IndexedAIP.class)
      .whenComplete((result, error) -> {
        if (error != null) {
          LOGGER.error("Fallback ghost tree query failed", error);
          if (myGeneration != loadGeneration) return;
          rootsLoading = false;
          rootsLoaded = true;
          return;
        }
        List<IndexedAIP> aips = result.getResults();
        if (aips.isEmpty()) {
          if (myGeneration != loadGeneration) return;
          rootsLoading = false;
          rootsLoaded = true;
          return;
        }
        final boolean truncated = aips.size() == TREE_MAX_CHILDREN;
        if (truncated) {
          LOGGER.warn("Fallback ghost tree capped at " + TREE_MAX_CHILDREN + " AIPs; some accessible objects may not be shown");
        }

        // Bygg resolvedAncestors: börja med alla tillgängliga AIP:er
        final Map<String, IndexedAIP> resolvedAncestors = new HashMap<>();
        for (IndexedAIP aip : aips) {
          resolvedAncestors.put(aip.getId(), aip);
        }

        // Samla förfäder-ID:n som ännu inte är kända
        Set<String> ancestorIdsToResolve = new LinkedHashSet<>();
        for (IndexedAIP aip : aips) {
          if (aip.getAncestors() != null) {
            for (String ancId : aip.getAncestors()) {
              if (!resolvedAncestors.containsKey(ancId)) {
                ancestorIdsToResolve.add(ancId);
              }
            }
          }
        }

        if (ancestorIdsToResolve.isEmpty()) {
          buildAndFinalizeFallbackTree(aips, resolvedAncestors, truncated, myGeneration);
          return;
        }

        // Slå upp okända förfäder i batchar (#643)
        resolveAncestors(ancestorIdsToResolve).whenComplete((resolvedBatch, err) -> {
          if (myGeneration != loadGeneration) return;
          if (err != null) {
            // Tekniskt fel, inte behörighetsbrist: rita inte förfäderna som "Åtkomst saknas"
            LOGGER.error("Could not resolve fallback-tree ancestors", err);
            rootsLoading = false;
            rootsLoaded = true;
            showRootLoadError();
            return;
          }
          resolvedAncestors.putAll(resolvedBatch);
          buildAndFinalizeFallbackTree(aips, resolvedAncestors, truncated, myGeneration);
        });
      });
  }

  private void buildAndFinalizeFallbackTree(List<IndexedAIP> aips,
      Map<String, IndexedAIP> resolvedAncestors, boolean truncated, int expectedGeneration) {
    Map<String, CatalogTreeNode> nodeMap = new LinkedHashMap<>();
    List<CatalogTreeNode> roots = new ArrayList<>();
    for (IndexedAIP aip : aips) {
      List<String> ancestorIds = aip.getAncestors() != null
        ? new ArrayList<>(aip.getAncestors())
        : new ArrayList<>();
      Collections.reverse(ancestorIds);
      insertChain(ancestorIds, aip, resolvedAncestors, nodeMap, roots);
    }
    if (truncated) {
      CatalogTreeNode.collapseIncompleteBranches(nodeMap.values());
    }
    finalizeFallbackTree(roots, expectedGeneration);
  }

  /**
   * Bygger en nod-kedja top-till-bottom. Förfäder vars ID finns i resolvedAncestors
   * får riktiga noder; övriga blir ghost-noder. Tillgängliga förfäder med en nivå som
   * döljs av ui.tree.levels hoppas över, så att deras ättlingar hängs på närmaste
   * synliga förfader. Noder dedupliceras via nodeMap.
   */
  private void insertChain(List<String> ancestorIds, IndexedAIP targetAip,
      Map<String, IndexedAIP> resolvedAncestors, Map<String, CatalogTreeNode> nodeMap,
      List<CatalogTreeNode> roots) {
    CatalogTreeNode parent = null;
    int nodeDepth = 0;
    for (String ancId : ancestorIds) {
      if (nodeMap.containsKey(ancId)) {
        parent = nodeMap.get(ancId);
        nodeDepth++;
        continue;
      }
      CatalogTreeNode node;
      if (resolvedAncestors.containsKey(ancId)) {
        IndexedAIP anc = resolvedAncestors.get(ancId);
        if (!TreeLevelFilter.isShown(anc.getLevel())) continue;
        node = new CatalogTreeNode(anc.getId(), anc.getTitle(), anc.getLevel(), nodeDepth);
      } else {
        node = CatalogTreeNode.createGhostNode(nodeDepth);
      }
      nodeMap.put(ancId, node);
      if (parent == null) roots.add(node);
      else parent.addPrebuiltChild(node);
      parent = node;
      nodeDepth++;
    }
    if (nodeMap.containsKey(targetAip.getId())) return;
    CatalogTreeNode targetNode = new CatalogTreeNode(
      targetAip.getId(), targetAip.getTitle(), targetAip.getLevel(), nodeDepth);
    nodeMap.put(targetAip.getId(), targetNode);
    if (parent == null) roots.add(targetNode);
    else parent.addPrebuiltChild(targetNode);
  }

  private void finalizeFallbackTree(List<CatalogTreeNode> roots, int expectedGeneration) {
    if (expectedGeneration != loadGeneration) return;
    for (CatalogTreeNode root : roots) {
      rootNodes.put(root.getAipId(), root);
      treeBody.add(root);
    }
    rootsLoading = false;
    rootsLoaded = true;
    if (pendingRevealAipId != null) {
      String id = pendingRevealAipId;
      pendingRevealAipId = null;
      doRevealAip(id);
    }
  }

  public void revealAip(String aipId) {
    if (!rootsLoaded) {
      pendingRevealAipId = aipId;
      if (!rootsLoading) {
        loadRootNodes();
      }
      return;
    }
    doRevealAip(aipId);
  }

  private void doRevealAip(String aipId) {
    final int myRevealGen = ++revealGeneration;
    // Hämta AIP:et för att få Solr-fältets förfäder-ID:n (fullständig kedja, inklusive otillgängliga)
    Services service = new Services(messages.catalogTreeReasonGetAncestors(), "get");
    service.rodaEntityRestService(
      s -> s.findByUuid(aipId, LocaleInfo.getCurrentLocale().getLocaleName()),
      IndexedAIP.class)
      .whenComplete((aip, error) -> {
        if (myRevealGen != revealGeneration) return;
        if (error != null) {
          LOGGER.warn("Could not fetch AIP " + aipId + " for tree sync, skipping");
          return;
        }
        List<String> ancestorIds = aip.getAncestors(); // bottom-to-top från Solr
        if (ancestorIds == null || ancestorIds.isEmpty()) {
          selectNode(aipId);
          return;
        }
        List<String> topToBottom = new ArrayList<>(ancestorIds);
        Collections.reverse(topToBottom);
        expandChainByIds(topToBottom, 0, aipId);
      });
  }

  /**
   * Expanderar förfäder i trädet baserat på ID-lista (top-till-bottom).
   * Otillgängliga förfäder (ghost-noder) hoppas över — de är alltid expanderade.
   * Reala noder expanderas i ordning; när sista förfadern är klar väljs målnoden.
   */
  private void expandChainByIds(List<String> ancestorIds, int index, String targetId) {
    if (index >= ancestorIds.size()) {
      selectNode(targetId);
      return;
    }
    String ancestorId = ancestorIds.get(index);
    CatalogTreeNode node = findNode(ancestorId, rootNodes);
    if (node == null || node.isGhostNode()) {
      // Antingen otillgänglig (ghost, redan expanderad) eller ännu inte synlig — fortsätt
      expandChainByIds(ancestorIds, index + 1, targetId);
      return;
    }
    node.expand(new com.google.gwt.user.client.Command() {
      @Override
      public void execute() {
        expandChainByIds(ancestorIds, index + 1, targetId);
      }
    });
  }

  public void clearSelection() {
    if (selectedNode != null) {
      selectedNode.deselect();
      selectedNode = null;
    }
    headerTitle.addStyleName("active");
  }

  private void selectNode(String aipId) {
    headerTitle.removeStyleName("active");
    if (selectedNode != null) selectedNode.deselect();
    CatalogTreeNode node = findNode(aipId, rootNodes);
    if (node != null) {
      selectedNode = node;
      node.select();
    }
  }

  private CatalogTreeNode findNode(String aipId, Map<String, CatalogTreeNode> nodes) {
    if (nodes.containsKey(aipId)) return nodes.get(aipId);
    for (CatalogTreeNode node : nodes.values()) {
      CatalogTreeNode found = findNode(aipId, node.getChildNodes());
      if (found != null) return found;
    }
    return null;
  }

  public void removeNodeAnywhere(String aipId) {
    CatalogTreeNode rootNode = rootNodes.remove(aipId);
    if (rootNode != null) {
      rootNode.removeFromParent();
    } else {
      removeNodeFromSubtree(aipId, rootNodes);
    }
    if (selectedNode != null && aipId.equals(selectedNode.getAipId())) {
      clearSelection();
    }
  }

  private boolean removeNodeFromSubtree(String aipId, Map<String, CatalogTreeNode> nodes) {
    for (CatalogTreeNode node : nodes.values()) {
      if (node.getChildNodes().containsKey(aipId)) {
        node.removeChild(aipId);
        return true;
      }
      if (removeNodeFromSubtree(aipId, node.getChildNodes())) {
        return true;
      }
    }
    return false;
  }

  public void removeNode(String aipId, String parentAipId) {
    if (parentAipId == null || parentAipId.isEmpty()) {
      CatalogTreeNode node = rootNodes.remove(aipId);
      if (node != null) {
        node.removeFromParent();
      }
    } else {
      CatalogTreeNode parent = findNode(parentAipId, rootNodes);
      if (parent != null) {
        parent.removeChild(aipId);
      }
    }
    if (selectedNode != null && aipId.equals(selectedNode.getAipId())) {
      clearSelection();
    }
  }

  public void refreshNodeTitle(String aipId) {
    CatalogTreeNode node = findNode(aipId, rootNodes);
    if (node == null) return;
    Services service = new Services(messages.catalogTreeReasonRetrieveAIP(), "get");
    service.rodaEntityRestService(
      s -> s.findByUuid(aipId, LocaleInfo.getCurrentLocale().getLocaleName()),
      IndexedAIP.class)
      .whenComplete((aip, error) -> {
        if (error != null) {
          // Node keeps its current title as fallback — non-critical background refresh
          LOGGER.error("Could not refresh title for AIP " + aipId + ": " + error.getMessage(), error);
          return;
        }
        node.updateTitle(aip.getTitle());
        node.updateLevel(aip.getLevel());
      });
  }

  public void reloadRootNodes() {
    loadRootNodes();
  }

  public void markStale() {
    rootsLoaded = false;
  }

  public void reloadIfStale() {
    if (!rootsLoaded && !rootsLoading) {
      loadRootNodes();
    }
  }

  public void refreshAfterMove(String oldParentId, String newParentId) {
    boolean rootInvolved = (oldParentId == null || oldParentId.isEmpty())
      || (newParentId == null || newParentId.isEmpty());
    if (rootInvolved) {
      loadRootNodes();
    } else {
      refreshSubtree(oldParentId);
      refreshSubtree(newParentId);
    }
  }

  public void refreshSubtree(String parentAipId) {
    if (parentAipId == null || parentAipId.isEmpty()) {
      // Mark stale without clearing the visible tree. loadRootNodes() is triggered
      // lazily by the next revealAip() call (e.g. after saving metadata in BrowseAIP).
      rootsLoaded = false;
    } else {
      CatalogTreeNode parent = findNode(parentAipId, rootNodes);
      if (parent != null) {
        parent.invalidateChildren();
      } else {
        invalidateNearestShownAncestor(parentAipId);
      }
    }
  }

  /**
   * Föräldern saknar nod i trädet, t.ex. för att dess nivå döljs av ui.tree.levels. Dess barn
   * hänger då under närmaste synliga förfader, som därför måste laddas om. Finns ingen sådan nod
   * markeras trädet som inaktuellt och laddas om vid nästa revealAip().
   */
  private void invalidateNearestShownAncestor(String aipId) {
    Services service = new Services(messages.catalogTreeReasonGetAncestors(), "get");
    service.rodaEntityRestService(
      s -> s.findByUuid(aipId, LocaleInfo.getCurrentLocale().getLocaleName()),
      IndexedAIP.class)
      .whenComplete((aip, error) -> {
        if (error != null) {
          LOGGER.warn("Could not fetch AIP " + aipId + " to refresh the catalog tree; marking it stale: "
            + error.getMessage());
          rootsLoaded = false;
          return;
        }
        List<String> ancestorIds = aip.getAncestors(); // bottom-to-top från Solr
        if (ancestorIds != null) {
          for (String ancestorId : ancestorIds) {
            CatalogTreeNode ancestor = findNode(ancestorId, rootNodes);
            if (ancestor != null && !ancestor.isGhostNode()) {
              ancestor.invalidateChildren();
              return;
            }
          }
        }
        rootsLoaded = false;
      });
  }
}
