/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE file at the root of the source
 * tree and available online at
 *
 * https://github.com/ETERNA-earkiv/ETERNA
 */
package org.roda.wui.client.common.utils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;

import org.roda.core.data.common.RodaConstants;
import org.roda.core.data.v2.index.IndexResult;
import org.roda.core.data.v2.index.filter.Filter;
import org.roda.core.data.v2.index.filter.NotSimpleFilterParameter;
import org.roda.core.data.v2.index.sublist.Sublist;
import org.roda.core.data.v2.ip.IndexedAIP;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * Tester för sidindelad hämtning av trädkandidater. En tillåten nod får inte
 * försvinna för att irrelevanta kandidater som sorteras före den fyller den
 * första sidan.
 */
@Test(groups = {RodaConstants.TEST_GROUP_ALL})
public class PagedAipFinderTest {

  private static List<IndexedAIP> aips(int n) {
    List<IndexedAIP> aips = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      IndexedAIP aip = new IndexedAIP();
      aip.setId("id-" + i);
      aips.add(aip);
    }
    return aips;
  }

  /** Finder som serverar {@code all} sida för sida och registrerar varje begärd sida. */
  private static Function<Sublist, CompletableFuture<IndexResult<IndexedAIP>>> finder(List<IndexedAIP> all,
    List<Integer> requestedOffsets) {
    return sublist -> {
      requestedOffsets.add(sublist.getFirstElementIndex());
      int from = Math.min(sublist.getFirstElementIndex(), all.size());
      int to = Math.min(from + sublist.getMaximumElementCount(), all.size());
      List<IndexedAIP> page = new ArrayList<>(all.subList(from, to));
      return CompletableFuture
        .completedFuture(new IndexResult<>(from, page.size(), all.size(), page, Collections.emptyList()));
    };
  }

  @Test
  public void findsKeptAipBehindAFullPageOfDiscardedCandidates() {
    List<IndexedAIP> all = aips(25);
    List<Integer> offsets = new ArrayList<>();

    PagedAipFinder.Result result = PagedAipFinder
      .collect(finder(all, offsets), 10, aip -> "id-23".equals(aip.getId()), 10, 1000).join();

    Assert.assertEquals(result.getAips().size(), 1);
    Assert.assertEquals(result.getAips().get(0).getId(), "id-23");
    Assert.assertFalse(result.isTruncated());
    Assert.assertEquals(offsets, List.of(0, 10, 20));
  }

  @Test
  public void collectsAllKeptAipsUntilResultsAreExhausted() {
    List<IndexedAIP> all = aips(25);
    List<Integer> offsets = new ArrayList<>();

    PagedAipFinder.Result result = PagedAipFinder.collect(finder(all, offsets), 10, aip -> true, 100, 1000).join();

    Assert.assertEquals(result.getAips().size(), 25);
    Assert.assertFalse(result.isTruncated());
    Assert.assertEquals(offsets.size(), 3);
  }

  @Test
  public void stopsAndMarksTruncatedWhenLimitIsReached() {
    List<Integer> offsets = new ArrayList<>();

    PagedAipFinder.Result result = PagedAipFinder.collect(finder(aips(25), offsets), 10, aip -> true, 5, 1000).join();

    Assert.assertEquals(result.getAips().size(), 5);
    Assert.assertTrue(result.isTruncated());
    Assert.assertEquals(offsets, List.of(0));
  }

  @Test
  public void stopsAndMarksTruncatedWhenScanLimitIsReached() {
    List<Integer> offsets = new ArrayList<>();

    PagedAipFinder.Result result = PagedAipFinder.collect(finder(aips(25), offsets), 10, aip -> false, 100, 20)
      .join();

    Assert.assertTrue(result.getAips().isEmpty());
    Assert.assertTrue(result.isTruncated());
    Assert.assertEquals(offsets, List.of(0, 10));
  }

  @Test
  public void emptyResultIsNotTruncated() {
    List<Integer> offsets = new ArrayList<>();

    PagedAipFinder.Result result = PagedAipFinder.collect(finder(aips(0), offsets), 10, aip -> true, 100, 1000)
      .join();

    Assert.assertTrue(result.getAips().isEmpty());
    Assert.assertFalse(result.isTruncated());
    Assert.assertEquals(offsets, List.of(0));
  }

  @Test
  public void exceptionInKeepFailsTheLookupInsteadOfHanging() {
    CompletableFuture<PagedAipFinder.Result> future = PagedAipFinder.collect(finder(aips(5), new ArrayList<>()), 10,
      aip -> {
        throw new IllegalStateException("trasigt predikat");
      }, 100, 1000);

    Assert.assertTrue(future.isCompletedExceptionally());
  }

  @Test
  public void excludesDescendantsOfFewShownNodesInTheQuery() {
    Filter filter = new Filter();

    boolean applied = PagedAipFinder.excludeDescendantsOf(filter, List.of("a", "b"));

    Assert.assertTrue(applied);
    Assert.assertEquals(filter.getParameters().size(), 2);
    NotSimpleFilterParameter first = (NotSimpleFilterParameter) filter.getParameters().get(0);
    Assert.assertEquals(first.getName(), RodaConstants.AIP_ANCESTORS);
    Assert.assertEquals(first.getValue(), "a");
  }

  @Test
  public void leavesTheQueryAloneWhenTooManyNodesAreShown() {
    Filter filter = new Filter();
    List<String> ids = new ArrayList<>();
    for (int i = 0; i <= PagedAipFinder.MAX_EXCLUDED_IDS; i++) {
      ids.add("id-" + i);
    }

    Assert.assertFalse(PagedAipFinder.excludeDescendantsOf(filter, ids));
    Assert.assertTrue(filter.getParameters().isEmpty());
  }

  @Test
  public void failedPageFailsTheWholeLookup() {
    Function<Sublist, CompletableFuture<IndexResult<IndexedAIP>>> failing = sublist -> {
      CompletableFuture<IndexResult<IndexedAIP>> future = new CompletableFuture<>();
      future.completeExceptionally(new IllegalStateException("Solr nere"));
      return future;
    };

    try {
      PagedAipFinder.collect(failing, 10, aip -> true, 100, 1000).join();
      Assert.fail("Förväntade att uppslagningen misslyckas");
    } catch (CompletionException e) {
      Assert.assertTrue(e.getCause() instanceof IllegalStateException);
    }
  }
}
