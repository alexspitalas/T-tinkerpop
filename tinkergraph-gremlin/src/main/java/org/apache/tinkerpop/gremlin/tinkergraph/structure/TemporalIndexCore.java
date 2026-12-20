/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.tinkerpop.gremlin.tinkergraph.structure;

import org.apache.tinkerpop.gremlin.process.traversal.Temporal;
import org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedIntervalRelation;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Thread-safe per-key temporal index store combining an {@link IntervalTree} for bounded/semi-bounded lifetimes
 * with an O(1) {@code unboundedElements} set for open-world {@link Lifetime#UNBOUNDED} entries. Supports both
 * single-valued keys (such as {@link Lifetime#TEMPORAL_INTERVALS}) and multi-valued ({@code list}/{@code set})
 * custom temporal properties.
 * <p>
 * Guarded by a {@link ReentrantReadWriteLock} so concurrent queries observe a consistent snapshot across the
 * interval tree, lifetime tracking map, and unbounded set.
 *
 * @param <K> indexed entry type ({@code T} for non-transactional graphs, {@code TinkerElementContainer<T>} for
 *            transactional graphs)
 */
final class TemporalIndexCore<K> {

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private IntervalTree<K> tree = new IntervalTree<>();
    private final Map<K, Set<Lifetime>> indexedLifetimes = new HashMap<>();
    private final Set<K> unboundedElements = new HashSet<>();
    private final Set<K> invalidElements = new HashSet<>();

    /**
     * Evicts any previously indexed intervals for {@code entry} and marks {@code entry} as having invalid temporal
     * properties so subsequent temporal queries evaluate {@code entry} and surface the same validation error as an
     * unindexed scan (unless a subsequent property update restores a valid lifetime).
     */
    void markInvalid(final K entry) {
        lock.writeLock().lock();
        try {
            final Set<Lifetime> oldLifetimes = indexedLifetimes.remove(entry);
            if (oldLifetimes != null) {
                removeLifetimesFromStructures(entry, oldLifetimes);
            }
            invalidElements.add(entry);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Atomically replaces {@code entry}'s indexed lifetime with {@code newLifetime} (or removes it when
     * {@code newLifetime} is {@code null} or empty).
     */
    void update(final K entry, final Lifetime newLifetime) {
        final Lifetime normalized = (newLifetime != null && !newLifetime.isEmpty()) ? newLifetime : null;
        updateAll(entry, normalized == null ? Collections.emptySet() : Collections.singleton(normalized));
    }

    /**
     * Atomically replaces all indexed lifetimes for {@code entry} with {@code newLifetimes} (or removes {@code entry}
     * when {@code newLifetimes} has no non-empty lifetimes).
     */
    void updateAll(final K entry, final Collection<Lifetime> newLifetimes) {
        final Set<Lifetime> normalized = normalizeLifetimes(newLifetimes);
        lock.writeLock().lock();
        try {
            invalidElements.remove(entry);
            final Set<Lifetime> oldLifetimes = indexedLifetimes.get(entry);
            if (normalized.isEmpty()) {
                if (oldLifetimes == null) {
                    return;
                }
                indexedLifetimes.remove(entry);
                removeLifetimesFromStructures(entry, oldLifetimes);
                return;
            }
            if (normalized.equals(oldLifetimes)) {
                return;
            }
            if (oldLifetimes != null) {
                removeLifetimesFromStructures(entry, oldLifetimes);
            }
            indexedLifetimes.put(entry, normalized);
            addLifetimesToStructures(entry, normalized);
        } finally {
            lock.writeLock().unlock();
        }
    }

    private static Set<Lifetime> normalizeLifetimes(final Collection<Lifetime> lifetimes) {
        if (lifetimes == null || lifetimes.isEmpty()) {
            return Collections.emptySet();
        }
        if (lifetimes.size() == 1) {
            final Lifetime single = lifetimes.iterator().next();
            return (single == null || single.isEmpty()) ? Collections.emptySet() : Collections.singleton(single);
        }
        Set<Lifetime> result = null;
        for (final Lifetime lt : lifetimes) {
            if (lt != null && !lt.isEmpty()) {
                if (result == null) {
                    result = new HashSet<>();
                }
                result.add(lt);
            }
        }
        return (result == null || result.isEmpty()) ? Collections.emptySet() : result;
    }

    private void removeLifetimesFromStructures(final K entry, final Set<Lifetime> lifetimes) {
        for (final Lifetime lt : lifetimes) {
            if (lt.isUnbounded()) {
                unboundedElements.remove(entry);
            } else {
                final int count = lt.getIntervalCount();
                for (int i = 0; i < count; i++) {
                    tree.remove(lt.getStartMillis(i), lt.getEndMillis(i), entry);
                }
            }
        }
    }

    private void addLifetimesToStructures(final K entry, final Set<Lifetime> lifetimes) {
        for (final Lifetime lt : lifetimes) {
            if (lt.isUnbounded()) {
                unboundedElements.add(entry);
            } else {
                final int count = lt.getIntervalCount();
                for (int i = 0; i < count; i++) {
                    tree.put(lt.getStartMillis(i), lt.getEndMillis(i), entry);
                }
            }
        }
    }

    void remove(final K entry) {
        updateAll(entry, Collections.emptySet());
    }

    /**
     * Queries candidate entries using Ligozat's (AAAI-91) endpoint inequations on the {@link IntervalTree}
     * combined with {@code unboundedElements} when {@link Lifetime#UNBOUNDED} can satisfy {@code temporalOp}.
     */
    Set<K> query(final Temporal temporalOp, final Lifetime queryLifetime) {
        if (queryLifetime == null || queryLifetime.isEmpty()) {
            return Collections.emptySet();
        }
        final int count = queryLifetime.getIntervalCount();
        final long maxQueryStart = queryLifetime.getStartMillis(count - 1);
        final long minQueryEnd = queryLifetime.getEndMillis(0);

        lock.readLock().lock();
        try {
            if (indexedLifetimes.isEmpty() && invalidElements.isEmpty()) {
                return Collections.emptySet();
            }
            final Set<K> candidates = new HashSet<>();
            if (!indexedLifetimes.isEmpty()) {
                switch (temporalOp) {
                    case precedes:
                        candidates.addAll(tree.searchEndingBefore(maxQueryStart));
                        break;
                    case meets:
                        for (int i = 0; i < count; i++) {
                            candidates.addAll(tree.searchByEndTime(queryLifetime.getStartMillis(i)));
                        }
                        break;
                    case succeeds:
                        candidates.addAll(tree.searchStartingAfter(minQueryEnd));
                        break;
                    case metBy:
                        for (int i = 0; i < count; i++) {
                            candidates.addAll(tree.searchByStartTime(queryLifetime.getEndMillis(i)));
                        }
                        break;
                    case starts:
                    case startedBy:
                    case eq:
                        for (int i = 0; i < count; i++) {
                            candidates.addAll(tree.searchByStartTime(queryLifetime.getStartMillis(i)));
                        }
                        break;
                    case finishes:
                    case finishedBy:
                        for (int i = 0; i < count; i++) {
                            candidates.addAll(tree.searchByEndTime(queryLifetime.getEndMillis(i)));
                        }
                        break;
                    default:
                        for (int i = 0; i < count; i++) {
                            candidates.addAll(tree.searchOverlaps(queryLifetime.getStartMillis(i), queryLifetime.getEndMillis(i)));
                        }
                        break;
                }
                if (!unboundedElements.isEmpty() && TemporalIndex.canMatchUnbounded(temporalOp, queryLifetime)) {
                    candidates.addAll(unboundedElements);
                }
            }
            if (!invalidElements.isEmpty()) {
                candidates.addAll(invalidElements);
            }
            return candidates;
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Estimates in O(log M) time the exact number of interval-index entries (plus unbounded/invalid elements)
     * that {@link #query(Temporal, Lifetime)} will visit.
     */
    int estimateCandidateCount(final Temporal temporalOp, final Lifetime queryLifetime) {
        if (queryLifetime == null || queryLifetime.isEmpty()) {
            return 0;
        }
        final int count = queryLifetime.getIntervalCount();
        final long maxQueryStart = queryLifetime.getStartMillis(count - 1);
        final long minQueryEnd = queryLifetime.getEndMillis(0);

        lock.readLock().lock();
        try {
            if (indexedLifetimes.isEmpty() && invalidElements.isEmpty()) {
                return 0;
            }
            long est = 0L;
            if (!indexedLifetimes.isEmpty()) {
                switch (temporalOp) {
                    case precedes:
                        est += tree.countEndingBefore(maxQueryStart);
                        break;
                    case meets:
                        for (int i = 0; i < count; i++) {
                            est += tree.countByEndTime(queryLifetime.getStartMillis(i));
                        }
                        break;
                    case succeeds:
                        est += tree.countStartingAfter(minQueryEnd);
                        break;
                    case metBy:
                        for (int i = 0; i < count; i++) {
                            est += tree.countByStartTime(queryLifetime.getEndMillis(i));
                        }
                        break;
                    case starts:
                    case startedBy:
                    case eq:
                        for (int i = 0; i < count; i++) {
                            est += tree.countByStartTime(queryLifetime.getStartMillis(i));
                        }
                        break;
                    case finishes:
                    case finishedBy:
                        for (int i = 0; i < count; i++) {
                            est += tree.countByEndTime(queryLifetime.getEndMillis(i));
                        }
                        break;
                    default:
                        for (int i = 0; i < count; i++) {
                            est += tree.countOverlaps(queryLifetime.getStartMillis(i), queryLifetime.getEndMillis(i));
                        }
                        break;
                }
                if (!unboundedElements.isEmpty() && TemporalIndex.canMatchUnbounded(temporalOp, queryLifetime)) {
                    est += unboundedElements.size();
                }
            }
            est += invalidElements.size();
            return est > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) est;
        } finally {
            lock.readLock().unlock();
        }
    }

    private enum ConvexProbeKind {
        NONE,
        BY_START_QS, BY_START_QE,
        BY_END_QS, BY_END_QE,
        OVERLAPS,
        END_BEFORE_QS, END_AT_OR_BEFORE_QS, END_BEFORE_QE, END_AT_OR_BEFORE_QE,
        START_AFTER_QE, START_AT_OR_AFTER_QE, START_AFTER_QS, START_AT_OR_AFTER_QS
    }

    private ConvexProbeKind selectBestConvexProbeUnlocked(final GeneralizedIntervalRelation rel, final long qS, final long qE) {
        if (qS >= qE) {
            return ConvexProbeKind.NONE;
        }
        final int l1 = rel.getLower().getZone(1);
        final int u1 = rel.getUpper().getZone(1);
        final int l2 = rel.getLower().getZone(2);
        final int u2 = rel.getUpper().getZone(2);

        ConvexProbeKind bestKind = ConvexProbeKind.NONE;
        int bestCount = Integer.MAX_VALUE;

        if (l1 == 1 && u1 == 1) {
            final int c = tree.countByStartTime(qS);
            if (c < bestCount) { bestCount = c; bestKind = ConvexProbeKind.BY_START_QS; }
        } else if (l1 == 3 && u1 == 3) {
            final int c = tree.countByStartTime(qE);
            if (c < bestCount) { bestCount = c; bestKind = ConvexProbeKind.BY_START_QE; }
        }
        if (l2 == 1 && u2 == 1) {
            final int c = tree.countByEndTime(qS);
            if (c < bestCount) { bestCount = c; bestKind = ConvexProbeKind.BY_END_QS; }
        } else if (l2 == 3 && u2 == 3) {
            final int c = tree.countByEndTime(qE);
            if (c < bestCount) { bestCount = c; bestKind = ConvexProbeKind.BY_END_QE; }
        }
        if (u1 <= 2 && l2 >= 2) {
            final int c = tree.countOverlaps(qS, qE);
            if (c < bestCount) { bestCount = c; bestKind = ConvexProbeKind.OVERLAPS; }
        }
        if (u2 == 0) {
            final int c = tree.countEndingBefore(qS);
            if (c < bestCount) { bestCount = c; bestKind = ConvexProbeKind.END_BEFORE_QS; }
        } else if (u2 == 1) {
            final int c = tree.countEndingAtOrBefore(qS);
            if (c < bestCount) { bestCount = c; bestKind = ConvexProbeKind.END_AT_OR_BEFORE_QS; }
        } else if (u2 == 2) {
            final int c = tree.countEndingBefore(qE);
            if (c < bestCount) { bestCount = c; bestKind = ConvexProbeKind.END_BEFORE_QE; }
        } else if (u2 == 3) {
            final int c = tree.countEndingAtOrBefore(qE);
            if (c < bestCount) { bestCount = c; bestKind = ConvexProbeKind.END_AT_OR_BEFORE_QE; }
        }
        if (l1 == 4) {
            final int c = tree.countStartingAfter(qE);
            if (c < bestCount) { bestCount = c; bestKind = ConvexProbeKind.START_AFTER_QE; }
        } else if (l1 == 3) {
            final int c = tree.countStartingAtOrAfter(qE);
            if (c < bestCount) { bestCount = c; bestKind = ConvexProbeKind.START_AT_OR_AFTER_QE; }
        } else if (l1 == 2) {
            final int c = tree.countStartingAfter(qS);
            if (c < bestCount) { bestCount = c; bestKind = ConvexProbeKind.START_AFTER_QS; }
        } else if (l1 == 1) {
            final int c = tree.countStartingAtOrAfter(qS);
            if (c < bestCount) { bestCount = c; bestKind = ConvexProbeKind.START_AT_OR_AFTER_QS; }
        }
        return bestKind;
    }

    private int probeCountUnlocked(final ConvexProbeKind kind, final long qS, final long qE) {
        switch (kind) {
            case BY_START_QS: return tree.countByStartTime(qS);
            case BY_START_QE: return tree.countByStartTime(qE);
            case BY_END_QS: return tree.countByEndTime(qS);
            case BY_END_QE: return tree.countByEndTime(qE);
            case OVERLAPS: return tree.countOverlaps(qS, qE);
            case END_BEFORE_QS: return tree.countEndingBefore(qS);
            case END_AT_OR_BEFORE_QS: return tree.countEndingAtOrBefore(qS);
            case END_BEFORE_QE: return tree.countEndingBefore(qE);
            case END_AT_OR_BEFORE_QE: return tree.countEndingAtOrBefore(qE);
            case START_AFTER_QE: return tree.countStartingAfter(qE);
            case START_AT_OR_AFTER_QE: return tree.countStartingAtOrAfter(qE);
            case START_AFTER_QS: return tree.countStartingAfter(qS);
            case START_AT_OR_AFTER_QS: return tree.countStartingAtOrAfter(qS);
            default: return Integer.MAX_VALUE;
        }
    }

    private void executeConvexProbeUnlocked(final ConvexProbeKind kind, final long qS, final long qE, final Set<K> out) {
        switch (kind) {
            case BY_START_QS: out.addAll(tree.searchByStartTime(qS)); break;
            case BY_START_QE: out.addAll(tree.searchByStartTime(qE)); break;
            case BY_END_QS: out.addAll(tree.searchByEndTime(qS)); break;
            case BY_END_QE: out.addAll(tree.searchByEndTime(qE)); break;
            case OVERLAPS: out.addAll(tree.searchOverlaps(qS, qE)); break;
            case END_BEFORE_QS: out.addAll(tree.searchEndingBefore(qS)); break;
            case END_AT_OR_BEFORE_QS: out.addAll(tree.searchEndingAtOrBefore(qS)); break;
            case END_BEFORE_QE: out.addAll(tree.searchEndingBefore(qE)); break;
            case END_AT_OR_BEFORE_QE: out.addAll(tree.searchEndingAtOrBefore(qE)); break;
            case START_AFTER_QE: out.addAll(tree.searchStartingAfter(qE)); break;
            case START_AT_OR_AFTER_QE: out.addAll(tree.searchStartingAtOrAfter(qE)); break;
            case START_AFTER_QS: out.addAll(tree.searchStartingAfter(qS)); break;
            case START_AT_OR_AFTER_QS: out.addAll(tree.searchStartingAtOrAfter(qS)); break;
            default: break;
        }
    }

    /**
     * Estimates in O(log M) time the exact minimum candidate-entry work to probe a convex
     * {@code \Pi(2, 2)} relation, returning {@code -1} if any query sub-interval is not indexable.
     */
    int estimateConvexCandidateCount(final GeneralizedIntervalRelation rel, final Lifetime queryLifetime) {
        if (!TemporalIndex.supportsConvex(rel) || queryLifetime == null || queryLifetime.isEmpty()) {
            return -1;
        }
        final int count = queryLifetime.getIntervalCount();
        lock.readLock().lock();
        try {
            if (indexedLifetimes.isEmpty() && invalidElements.isEmpty()) {
                return 0;
            }
            long est = 0L;
            if (!indexedLifetimes.isEmpty()) {
                for (int i = 0; i < count; i++) {
                    final long qS = queryLifetime.getStartMillis(i);
                    final long qE = queryLifetime.getEndMillis(i);
                    final ConvexProbeKind best = selectBestConvexProbeUnlocked(rel, qS, qE);
                    if (best == ConvexProbeKind.NONE) {
                        return -1;
                    }
                    est += probeCountUnlocked(best, qS, qE);
                }
                if (!unboundedElements.isEmpty() && TemporalIndex.canMatchUnboundedConvex(rel, queryLifetime)) {
                    est += unboundedElements.size();
                }
            }
            est += invalidElements.size();
            return est > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) est;
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Probes the interval tree for candidate entries satisfying the convex {@code \Pi(2, 2)} lattice interval,
     * selecting the lowest-cardinality endpoint/overlap probe per query sub-interval.
     */
    Set<K> queryConvex(final GeneralizedIntervalRelation rel, final Lifetime queryLifetime) {
        if (!TemporalIndex.supportsConvex(rel) || queryLifetime == null || queryLifetime.isEmpty()) {
            return Collections.emptySet();
        }
        final int count = queryLifetime.getIntervalCount();
        lock.readLock().lock();
        try {
            if (indexedLifetimes.isEmpty() && invalidElements.isEmpty()) {
                return Collections.emptySet();
            }
            final Set<K> candidates = new HashSet<>();
            if (!indexedLifetimes.isEmpty()) {
                for (int i = 0; i < count; i++) {
                    final long qS = queryLifetime.getStartMillis(i);
                    final long qE = queryLifetime.getEndMillis(i);
                    final ConvexProbeKind best = selectBestConvexProbeUnlocked(rel, qS, qE);
                    if (best == ConvexProbeKind.NONE) {
                        candidates.addAll(indexedLifetimes.keySet());
                        break;
                    }
                    executeConvexProbeUnlocked(best, qS, qE, candidates);
                }
                if (!unboundedElements.isEmpty() && TemporalIndex.canMatchUnboundedConvex(rel, queryLifetime)) {
                    candidates.addAll(unboundedElements);
                }
            }
            if (!invalidElements.isEmpty()) {
                candidates.addAll(invalidElements);
            }
            return candidates;
        } finally {
            lock.readLock().unlock();
        }
    }

    void clear() {
        lock.writeLock().lock();
        try {
            tree = new IntervalTree<>();
            indexedLifetimes.clear();
            unboundedElements.clear();
            invalidElements.clear();
        } finally {
            lock.writeLock().unlock();
        }
    }
}
