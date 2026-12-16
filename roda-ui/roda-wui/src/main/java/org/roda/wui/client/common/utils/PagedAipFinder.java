/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE file at the root of the source
 * tree and available online at
 *
 * https://github.com/ETERNA-earkiv/ETERNA
 */
package org.roda.wui.client.common.utils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Predicate;

import org.roda.core.data.common.RodaConstants;
import org.roda.core.data.v2.index.IndexResult;
import org.roda.core.data.v2.index.filter.Filter;
import org.roda.core.data.v2.index.filter.NotSimpleFilterParameter;
import org.roda.core.data.v2.index.sublist.Sublist;
import org.roda.core.data.v2.ip.IndexedAIP;

/**
 * Hämtar trädkandidater sida för sida och behåller dem som {@code keep} godtar.
 * En gräns på antalet poster i själva frågan räcker inte: kandidater som sorteras
 * först men sedan kastas (t.ex. ättlingar under redan synliga noder) kan fylla hela
 * svaret, så att tillåtna noder bakom dolda nivåer aldrig hämtas. Här gäller
 * gränsen i stället de behållna posterna.
 */
public final class PagedAipFinder {

  /** Högsta antal noder att utesluta i en fråga; marginal under Solrs gräns på 1024 boolean clauses. */
  public static final int MAX_EXCLUDED_IDS = 500;

  private PagedAipFinder() {
    // utility class
  }

  /** Behållna AIP:er och om hämtningen avbröts innan alla kandidater gåtts igenom. */
  public static final class Result {
    private final List<IndexedAIP> aips;
    private final boolean truncated;

    Result(List<IndexedAIP> aips, boolean truncated) {
      this.aips = Collections.unmodifiableList(aips);
      this.truncated = truncated;
    }

    public List<IndexedAIP> getAips() {
      return aips;
    }

    public boolean isTruncated() {
      return truncated;
    }
  }

  /**
   * Utesluter ättlingar till {@code ids} redan i frågan, om de är högst {@link #MAX_EXCLUDED_IDS}.
   * Ättlingar till redan visade noder nås via dem och ska inte hämtas; att kasta dem först i klienten
   * kan kräva att stora delar av arkivet läses in. Anroparen ska ändå behålla sitt klientfilter, som
   * gäller när filtret inte kunde läggas till.
   *
   * @return om filtret lades till
   */
  public static boolean excludeDescendantsOf(Filter filter, Collection<String> ids) {
    if (ids.size() > MAX_EXCLUDED_IDS) {
      return false;
    }
    for (String id : ids) {
      filter.add(new NotSimpleFilterParameter(RodaConstants.AIP_ANCESTORS, id));
    }
    return true;
  }

  /**
   * @param finder
   *          kör frågan för en sida
   * @param pageSize
   *          antal kandidater per anrop
   * @param keep
   *          vilka kandidater som ska behållas
   * @param limit
   *          högsta antal behållna AIP:er
   * @param maxScanned
   *          högsta antal kandidater att gå igenom, skydd mot mycket stora arkiv
   * @return behållna AIP:er i frågans ordning; misslyckas om något anrop misslyckas
   */
  public static CompletableFuture<Result> collect(Function<Sublist, CompletableFuture<IndexResult<IndexedAIP>>> finder,
    int pageSize, Predicate<IndexedAIP> keep, int limit, int maxScanned) {
    CompletableFuture<Result> done = new CompletableFuture<>();
    fetchPage(finder, 0, pageSize, keep, limit, maxScanned, new ArrayList<>(), done);
    return done;
  }

  private static void fetchPage(Function<Sublist, CompletableFuture<IndexResult<IndexedAIP>>> finder, int offset,
    int pageSize, Predicate<IndexedAIP> keep, int limit, int maxScanned, List<IndexedAIP> kept,
    CompletableFuture<Result> done) {
    finder.apply(new Sublist(offset, pageSize)).whenComplete((result, error) -> {
      if (error != null) {
        done.completeExceptionally(error);
        return;
      }
      try {
        List<IndexedAIP> page = result.getResults();
        for (IndexedAIP aip : page) {
          if (keep.test(aip)) {
            kept.add(aip);
            if (kept.size() >= limit) {
              done.complete(new Result(kept, true));
              return;
            }
          }
        }
        int next = offset + page.size();
        if (page.isEmpty() || next >= result.getTotalCount()) {
          done.complete(new Result(kept, false));
        } else if (next >= maxScanned) {
          done.complete(new Result(kept, true));
        } else {
          fetchPage(finder, next, pageSize, keep, limit, maxScanned, kept, done);
        }
      } catch (RuntimeException e) {
        // Annars slutförs aldrig anroparens framtid och trädet fastnar i laddningsläge
        done.completeExceptionally(e);
      }
    });
  }
}
