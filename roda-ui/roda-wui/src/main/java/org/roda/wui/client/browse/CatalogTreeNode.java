/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE file at the root of the source
 * tree and available online at
 *
 * https://github.com/ETERNA-earkiv/ETERNA
 */
package org.roda.wui.client.browse;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.roda.core.data.common.RodaConstants;
import org.roda.core.data.v2.index.FindRequest;
import org.roda.core.data.v2.index.filter.Filter;
import org.roda.core.data.v2.index.filter.NotSimpleFilterParameter;
import org.roda.core.data.v2.index.filter.OneOfManyFilterParameter;
import org.roda.core.data.v2.index.filter.SimpleFilterParameter;
import org.roda.core.data.v2.index.sort.SortParameter;
import org.roda.core.data.v2.index.sort.Sorter;
import org.roda.core.data.v2.index.sublist.Sublist;
import org.roda.core.data.v2.ip.IndexedAIP;
import org.roda.wui.client.common.utils.PagedAipFinder;
import org.roda.wui.client.common.utils.TreeLevelFilter;
import org.roda.wui.client.services.Services;
import org.roda.wui.common.client.ClientLogger;
import org.roda.wui.common.client.tools.DescriptionLevelUtils;
import org.roda.wui.common.client.tools.HistoryUtils;

import com.google.gwt.core.client.GWT;
import com.google.gwt.event.dom.client.ClickEvent;
import com.google.gwt.event.dom.client.ClickHandler;
import com.google.gwt.i18n.client.LocaleInfo;
import com.google.gwt.user.client.Command;
import com.google.gwt.user.client.ui.Anchor;
import com.google.gwt.user.client.ui.Composite;
import com.google.gwt.user.client.ui.FlowPanel;
import com.google.gwt.user.client.ui.HTML;
import com.google.gwt.user.client.ui.Label;

import config.i18n.client.ClientMessages;

public class CatalogTreeNode extends Composite {

  private static final ClientLogger LOGGER = new ClientLogger(CatalogTreeNode.class.getName());
  private static final ClientMessages messages = GWT.create(ClientMessages.class);
  /** Maximum number of child nodes to load per level in the catalog tree. */
  private static final int TREE_MAX_CHILDREN = 10_000;
  /** Maximum number of descendants scanned when looking for nodes behind hidden levels. */
  private static final int TREE_MAX_DESCENDANT_SCAN = 100_000;

  private static final String ICON_TOGGLE_COLLAPSED = "<span class='fas fa-chevron-right'></span>";
  private static final String ICON_TOGGLE_EXPANDED = "<span class='fas fa-chevron-down'></span>";
  private static final String ICON_TOGGLE_LOADING = "<span class='fas fa-circle-notch fa-spin'></span>";

  private final String aipId;
  private String title;
  private final int depth;
  private final FlowPanel rootPanel;
  private final FlowPanel rowPanel;
  private final FlowPanel childrenPanel;
  private final HTML toggleHtml;
  private HTML iconHtml;
  private final Map<String, CatalogTreeNode> childNodes = new HashMap<>();
  private Label titleLabel;

  private boolean expanded = false;
  private boolean loaded = false;
  private boolean isLeaf = false;
  /** Barnen hämtas; {@code loaded} sätts först när även kompletteringen är klar. */
  private boolean loading = false;
  /** Ökas av {@link #invalidateChildren()} så att svar från en tidigare laddning kastas. */
  private int loadGeneration = 0;
  /** Fortsättningar från {@link #expand(Command)} som väntar på att laddningen blir klar. */
  private final List<Command> pendingOnComplete = new ArrayList<>();
  private final boolean ghost;
  private static int ghostCounter = 0;

  public CatalogTreeNode(String aipId, String title, String level, int depth) {
    this.ghost = false;
    this.aipId = aipId;
    this.title = title;
    this.depth = depth;

    rootPanel = new FlowPanel();

    rowPanel = new FlowPanel();
    rowPanel.setStyleName("catalogTreeNode");

    for (int i = 0; i < depth; i++) {
      FlowPanel indent = new FlowPanel();
      indent.setStyleName("catalogTreeIndent");
      rowPanel.add(indent);
    }

    toggleHtml = new HTML(ICON_TOGGLE_COLLAPSED);
    toggleHtml.setStyleName("catalogTreeToggle");
    rowPanel.add(toggleHtml);

    iconHtml = new HTML(DescriptionLevelUtils.getElementLevelIconSafeHtml(level, false));
    iconHtml.setStyleName("catalogTreeIcon");
    rowPanel.add(iconHtml);

    titleLabel = new Label(title);
    titleLabel.setStyleName("catalogTreeLabel");
    rowPanel.add(titleLabel);

    childrenPanel = new FlowPanel();
    childrenPanel.setStyleName("catalogTreeNodeChildren");
    childrenPanel.setVisible(false);

    toggleHtml.addDomHandler(new ClickHandler() {
      @Override
      public void onClick(ClickEvent event) {
        event.stopPropagation();
        toggle();
      }
    }, ClickEvent.getType());

    rowPanel.addDomHandler(new ClickHandler() {
      @Override
      public void onClick(ClickEvent event) {
        HistoryUtils.newHistory(BrowseTop.RESOLVER, aipId);
      }
    }, ClickEvent.getType());

    rootPanel.add(rowPanel);
    rootPanel.add(childrenPanel);

    initWidget(rootPanel);
  }

  /** Skapar en ghost-nod som representerar ett AIP utan behörighet. */
  public static CatalogTreeNode createGhostNode(int depth) {
    return new CatalogTreeNode(depth);
  }

  private CatalogTreeNode(int depth) {
    this.ghost = true;
    this.aipId = "__ghost__" + (ghostCounter++);
    this.title = messages.catalogTreeGhostNodeLabel();
    this.depth = depth;

    rootPanel = new FlowPanel();

    rowPanel = new FlowPanel();
    rowPanel.setStyleName("catalogTreeNode ghost");

    for (int i = 0; i < depth; i++) {
      FlowPanel indent = new FlowPanel();
      indent.setStyleName("catalogTreeIndent");
      rowPanel.add(indent);
    }

    // Ghost-noder är alltid utfällda — visa nedåtpil precis som expanderade riktiga noder.
    toggleHtml = new HTML(ICON_TOGGLE_EXPANDED);
    toggleHtml.setStyleName("catalogTreeToggle");
    rowPanel.add(toggleHtml);

    iconHtml = new HTML(DescriptionLevelUtils.getElementLevelIconSafeHtml(RodaConstants.AIP_GHOST, false));
    iconHtml.setStyleName("catalogTreeIcon");
    rowPanel.add(iconHtml);

    titleLabel = new Label(this.title);
    titleLabel.setStyleName("catalogTreeLabel");
    rowPanel.add(titleLabel);

    childrenPanel = new FlowPanel();
    childrenPanel.setStyleName("catalogTreeNodeChildren");
    childrenPanel.setVisible(true);

    rootPanel.add(rowPanel);
    rootPanel.add(childrenPanel);

    loaded = true;
    expanded = true;

    initWidget(rootPanel);
  }

  public void toggle() {
    if (ghost || isLeaf) return;
    if (expanded) {
      collapse();
    } else {
      expand(null);
    }
  }

  public void expand(Command onComplete) {
    if (ghost) {
      if (onComplete != null) onComplete.execute();
      return;
    }
    if (isLeaf) {
      if (onComplete != null) onComplete.execute();
      return;
    }
    if (loaded) {
      childrenPanel.setVisible(true);
      expanded = true;
      toggleHtml.setHTML(ICON_TOGGLE_EXPANDED);
      if (onComplete != null) onComplete.execute();
      return;
    }
    // Vänta tills hela laddningen, inklusive kompletteringen under dolda nivåer, är klar,
    // så att t.ex. revealAip hittar en målnod som ligger bakom en dold nivå.
    if (onComplete != null) pendingOnComplete.add(onComplete);
    if (!loading) {
      loadChildren();
    } else if (!childNodes.isEmpty()) {
      // Direktbarnen är redan ritade medan kompletteringen pågår; visa dem igen om noden
      // fällts ihop under tiden.
      childrenPanel.setVisible(true);
      expanded = true;
      toggleHtml.setHTML(ICON_TOGGLE_EXPANDED);
    }
  }

  /** Markerar laddningen som klar och kör väntande fortsättningar. */
  private void finishLoading(int generation) {
    if (generation != loadGeneration) return;
    loading = false;
    loaded = true;
    List<Command> callbacks = new ArrayList<>(pendingOnComplete);
    pendingOnComplete.clear();
    for (Command callback : callbacks) {
      callback.execute();
    }
  }

  private void loadChildren() {
    final int generation = loadGeneration;
    loading = true;
    toggleHtml.setHTML(ICON_TOGGLE_LOADING);

    FindRequest findRequest = new FindRequest.FindRequestBuilder(
      TreeLevelFilter.apply(new Filter(new SimpleFilterParameter(RodaConstants.AIP_PARENT_ID, aipId))),
      false)
      .withSorter(new Sorter(new SortParameter(RodaConstants.AIP_TITLE_SORT, false)))
      .withSublist(new Sublist(0, TREE_MAX_CHILDREN))
      .build();

    Services service = new Services(messages.catalogTreeReasonListChildren(), "get");
    service.rodaEntityRestService(
      s -> s.find(findRequest, LocaleInfo.getCurrentLocale().getLocaleName()),
      IndexedAIP.class)
      .whenComplete((result, error) -> {
        if (generation != loadGeneration) return;
        if (error != null) {
          LOGGER.error("Failed to load children for AIP " + aipId, error);
          toggleHtml.setHTML(ICON_TOGGLE_COLLAPSED);
          showLoadError();
          return;
        }
        List<IndexedAIP> children = result.getResults();
        if (children.isEmpty()) {
          loadGhostChildrenFallback(false, generation);
          return;
        }
        for (IndexedAIP child : children) {
          CatalogTreeNode childNode = new CatalogTreeNode(child.getId(), child.getTitle(), child.getLevel(), depth + 1);
          childNodes.put(child.getId(), childNode);
          childrenPanel.add(childNode);
        }
        childrenPanel.setVisible(true);
        expanded = true;
        toggleHtml.setHTML(ICON_TOGGLE_EXPANDED);
        // Direktbarn som döljs av ui.tree.levels eller saknar behörighet kan ha
        // tillåtna ättlingar; bygg grenar till dem precis som för toppnoderna.
        loadGhostChildrenFallback(true, generation);
      });
  }

  /**
   * Söker tillgängliga ättlingar och bygger ghost-noder för otillgängliga mellannivåer.
   * Ättlingarna hämtas sidvis (se {@link PagedAipFinder}); förfäderna slås upp i batchar.
   *
   * @param supplementary
   *          {@code false}: inga direktbarn hittades (fallback). {@code true}: direktbarn
   *          är redan laddade; bygg bara grenar för ättlingar vars direktbarn inte visas
   *          (filtrerad nivå eller saknad behörighet). Fel loggas då utan att påverka
   *          de redan laddade barnen.
   */
  private void loadGhostChildrenFallback(final boolean supplementary, final int generation) {
    Filter filter = new Filter(new SimpleFilterParameter(RodaConstants.AIP_ANCESTORS, aipId));
    if (supplementary) {
      filter.add(new NotSimpleFilterParameter(RodaConstants.AIP_PARENT_ID, aipId));
      PagedAipFinder.excludeDescendantsOf(filter, childNodes.keySet());
    }
    final Filter treeFilter = TreeLevelFilter.apply(filter);
    final Services service = new Services(messages.catalogTreeReasonListChildren(), "get");
    // Sidindela så att ättlingar under synliga direktbarn, som kastas, inte kan fylla
    // svaret innan noder bakom dolda nivåer har hämtats.
    PagedAipFinder.collect(sublist -> {
      FindRequest findRequest = new FindRequest.FindRequestBuilder(treeFilter, false)
        .withSorter(new Sorter(new SortParameter(RodaConstants.AIP_TITLE_SORT, false)))
        .withSublist(sublist)
        .build();
      return service.rodaEntityRestService(
        s -> s.find(findRequest, LocaleInfo.getCurrentLocale().getLocaleName()),
        IndexedAIP.class);
    }, TREE_MAX_CHILDREN, desc -> !supplementary || !childNodes.containsKey(directChildIdOf(desc)),
      TREE_MAX_CHILDREN, TREE_MAX_DESCENDANT_SCAN)
      .whenComplete((found, error) -> {
        if (generation != loadGeneration) return;
        if (error != null) {
          if (supplementary) {
            LOGGER.warn("Supplementary descendant query failed for AIP " + aipId + "; tree may be incomplete: "
              + error.getMessage());
          } else {
            LOGGER.error("Ghost fallback: failed to query descendants for AIP " + aipId, error);
            markAsLeaf();
          }
          finishLoading(generation);
          return;
        }
        if (found.isTruncated()) {
          LOGGER.warn("Descendant lookup for AIP " + aipId + " capped; tree may be incomplete");
        }
        final boolean truncated = found.isTruncated();
        final List<IndexedAIP> descendants = new ArrayList<>(found.getAips());
        if (descendants.isEmpty()) {
          if (!supplementary) {
            markAsLeaf();
          }
          finishLoading(generation);
          return;
        }

        // Bygg resolvedAncestors: börja med alla tillgängliga ättlingar
        final Map<String, IndexedAIP> resolvedAncestors = new HashMap<>();
        for (IndexedAIP desc : descendants) {
          resolvedAncestors.put(desc.getId(), desc);
        }

        // Samla okända förfäder-ID:n (exklusive denna nod och redan kända)
        Set<String> ancestorIdsToResolve = new LinkedHashSet<>();
        for (IndexedAIP desc : descendants) {
          if (desc.getAncestors() != null) {
            for (String ancId : desc.getAncestors()) {
              if (!aipId.equals(ancId) && !resolvedAncestors.containsKey(ancId)) {
                ancestorIdsToResolve.add(ancId);
              }
            }
          }
        }

        if (ancestorIdsToResolve.isEmpty()) {
          buildGhostChildrenFromDescendants(descendants, resolvedAncestors, supplementary, truncated, generation);
          return;
        }

        // Hämta data för okända förfäder i batchar. Solr tillåter max 1024 OR-led per
        // fråga, så ett enda anrop för alla akter under en serie sprack och alla akter
        // ritades felaktigt som "Åtkomst saknas" (#643).
        Services s2 = new Services(messages.catalogTreeReasonGetAncestors(), "get");
        AncestorBatchResolver.resolve(ancestorIdsToResolve, batch -> {
          FindRequest ancestorRequest = new FindRequest.FindRequestBuilder(
            new Filter(new OneOfManyFilterParameter(RodaConstants.INDEX_UUID, batch)),
            false)
            .withSublist(new Sublist(0, batch.size()))
            .build();
          return s2.rodaEntityRestService(
            s -> s.find(ancestorRequest, LocaleInfo.getCurrentLocale().getLocaleName()),
            IndexedAIP.class);
        }).whenComplete((resolvedBatch, err) -> {
          if (generation != loadGeneration) return;
          if (err != null) {
            if (supplementary) {
              // Direktbarnen är redan ritade; "försök igen" skulle ladda dem en gång till.
              LOGGER.warn("Supplementary branches: could not resolve ancestors for AIP " + aipId + ": "
                + err.getMessage());
              finishLoading(generation);
              return;
            }
            // Tekniskt fel, inte behörighetsbrist: visa felmeddelande med "försök igen"
            // i stället för att rita mellannivåerna som otillgängliga.
            LOGGER.error("Ghost fallback: could not resolve ancestors for AIP " + aipId, err);
            toggleHtml.setHTML(ICON_TOGGLE_COLLAPSED);
            showLoadError();
            return;
          }
          resolvedAncestors.putAll(resolvedBatch);
          buildGhostChildrenFromDescendants(descendants, resolvedAncestors, supplementary, truncated, generation);
        });
      });
  }

  /**
   * ID för det direktbarn till denna nod som {@code desc} ligger under (eller {@code desc}
   * själv om den är ett direktbarn). {@code null} om noden inte finns bland förfäderna.
   */
  private String directChildIdOf(IndexedAIP desc) {
    List<String> ancestorIds = desc.getAncestors() != null ? new ArrayList<>(desc.getAncestors())
      : new ArrayList<>();
    Collections.reverse(ancestorIds);
    int index = ancestorIds.indexOf(aipId);
    if (index == -1) return null;
    return index + 1 < ancestorIds.size() ? ancestorIds.get(index + 1) : desc.getId();
  }

  private void buildGhostChildrenFromDescendants(List<IndexedAIP> descendants,
      Map<String, IndexedAIP> resolvedAncestors, boolean supplementary, boolean truncated, int generation) {
    if (generation != loadGeneration) return;
    // Kompletteringen får inte fälla ut en nod som användaren fällt ihop under tiden
    boolean keepCollapsed = supplementary && !expanded;
    Map<String, CatalogTreeNode> localNodeMap = new LinkedHashMap<>();
    List<CatalogTreeNode> directChildren = new ArrayList<>();
    for (IndexedAIP desc : descendants) {
      List<String> ancestorIds = desc.getAncestors() != null
        ? new ArrayList<>(desc.getAncestors())
        : new ArrayList<>();
      Collections.reverse(ancestorIds);
      insertGhostChainUnderNode(ancestorIds, desc, resolvedAncestors, localNodeMap, directChildren);
    }
    for (CatalogTreeNode child : directChildren) {
      addPrebuiltChild(child);
    }
    if (keepCollapsed && !directChildren.isEmpty()) {
      collapse();
    }
    if (truncated) {
      collapseIncompleteBranches(localNodeMap.values());
    }
    if (directChildren.isEmpty() && !supplementary) {
      markAsLeaf();
    }
    finishLoading(generation);
  }

  /**
   * Bygger ghost-kedja under denna nod baserat på förfäderslistan (top-till-bottom).
   * Förfäder vars ID finns i resolvedAncestors får riktiga noder; övriga blir ghost-noder.
   * Noder dedupliceras via localNodeMap med faktiska ID:n som nyckel.
   */
  private void insertGhostChainUnderNode(List<String> ancestorIds, IndexedAIP targetAip,
      Map<String, IndexedAIP> resolvedAncestors, Map<String, CatalogTreeNode> localNodeMap,
      List<CatalogTreeNode> directChildren) {

    int currentNodeIndex = -1;
    for (int i = 0; i < ancestorIds.size(); i++) {
      if (aipId.equals(ancestorIds.get(i))) {
        currentNodeIndex = i;
        break;
      }
    }
    if (currentNodeIndex == -1) return;

    CatalogTreeNode parent = null;
    int nodeDepth = depth + 1;
    for (int i = currentNodeIndex + 1; i < ancestorIds.size(); i++) {
      String ancId = ancestorIds.get(i);
      if (localNodeMap.containsKey(ancId)) {
        parent = localNodeMap.get(ancId);
        nodeDepth++;
        continue;
      }
      CatalogTreeNode node;
      if (resolvedAncestors.containsKey(ancId)) {
        IndexedAIP anc = resolvedAncestors.get(ancId);
        // Tillgänglig förfader med dold nivå (ui.tree.levels): hoppa över, ättlingarna
        // hängs på närmaste synliga förfader.
        if (!TreeLevelFilter.isShown(anc.getLevel())) continue;
        node = new CatalogTreeNode(anc.getId(), anc.getTitle(), anc.getLevel(), nodeDepth);
      } else {
        node = CatalogTreeNode.createGhostNode(nodeDepth);
      }
      localNodeMap.put(ancId, node);
      if (parent == null) directChildren.add(node);
      else parent.addPrebuiltChild(node);
      parent = node;
      nodeDepth++;
    }

    if (!localNodeMap.containsKey(targetAip.getId())) {
      CatalogTreeNode targetNode = new CatalogTreeNode(
        targetAip.getId(), targetAip.getTitle(), targetAip.getLevel(), nodeDepth);
      localNodeMap.put(targetAip.getId(), targetNode);
      if (parent == null) directChildren.add(targetNode);
      else parent.addPrebuiltChild(targetNode);
    }
  }

  /**
   * Efter en avkortad hämtning kan en förbyggd nod ha fått bara en del av sina barn. Riktiga noder
   * med barn återställs därför, så att de laddar alla sina barn när de fälls ut. Ghost-noder kan inte
   * laddas om och behåller de hämtade barnen.
   */
  public static void collapseIncompleteBranches(Collection<CatalogTreeNode> nodes) {
    for (CatalogTreeNode node : nodes) {
      if (!node.isGhostNode() && !node.getChildNodes().isEmpty()) {
        node.invalidateChildren();
      }
    }
  }

  private void markAsLeaf() {
    isLeaf = true;
    toggleHtml.setHTML("");
  }

  /** Laddningen misslyckades; väntande fortsättningar körs vid "försök igen". */
  private void showLoadError() {
    loading = false;
    FlowPanel errorPanel = new FlowPanel();
    errorPanel.setStyleName("catalogTreeNodeError");
    Label errorLabel = new Label(messages.catalogTreeLoadError());
    Anchor retryLink = new Anchor(messages.catalogTreeRetry());
    retryLink.addClickHandler(new ClickHandler() {
      @Override
      public void onClick(ClickEvent event) {
        errorPanel.removeFromParent();
        loaded = false;
        loadChildren();
      }
    });
    errorPanel.add(errorLabel);
    errorPanel.add(retryLink);
    rootPanel.insert(errorPanel, 1);
  }

  public void collapse() {
    if (ghost) return;
    childrenPanel.setVisible(false);
    expanded = false;
    toggleHtml.setHTML(ICON_TOGGLE_COLLAPSED);
  }

  /**
   * Lägger till ett förkonstruerat barn (används vid fallback ghost-träd).
   * Sätter noden som laddad och utfälld.
   */
  public void addPrebuiltChild(CatalogTreeNode child) {
    if (childNodes.containsKey(child.getAipId())) {
      return;
    }
    childNodes.put(child.getAipId(), child);
    childrenPanel.add(child);
    if (!ghost) {
      loaded = true;
      expanded = true;
      childrenPanel.setVisible(true);
      toggleHtml.setHTML(ICON_TOGGLE_EXPANDED);
    }
  }

  public boolean isGhostNode() {
    return ghost;
  }

  public void select() {
    rowPanel.addStyleName("selected");
  }

  public void deselect() {
    rowPanel.removeStyleName("selected");
  }

  public String getAipId() {
    return aipId;
  }

  public String getTitle() {
    return title;
  }

  public Map<String, CatalogTreeNode> getChildNodes() {
    return childNodes;
  }

  public void updateTitle(String newTitle) {
    title = newTitle != null ? newTitle : "";
    titleLabel.setText(title);
  }

  public void updateLevel(String level) {
    iconHtml.setHTML(DescriptionLevelUtils.getElementLevelIconSafeHtml(level, false));
  }

  public void removeChild(String aipId) {
    CatalogTreeNode child = childNodes.remove(aipId);
    if (child != null) {
      child.removeFromParent();
    }
    if (childNodes.isEmpty() && loaded) {
      markAsLeaf();
    }
  }

  public void invalidateChildren() {
    if (ghost) return;
    // Kasta svar från en pågående laddning, så att de gamla barnen inte läggs tillbaka.
    loadGeneration++;
    loading = false;
    pendingOnComplete.clear();
    loaded = false;
    expanded = false;
    isLeaf = false;
    childNodes.clear();
    childrenPanel.clear();
    childrenPanel.setVisible(false);
    toggleHtml.setHTML(ICON_TOGGLE_COLLAPSED);
  }
}
