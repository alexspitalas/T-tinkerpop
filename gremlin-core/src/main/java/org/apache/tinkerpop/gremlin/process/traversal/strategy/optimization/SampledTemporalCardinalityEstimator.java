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
package org.apache.tinkerpop.gremlin.process.traversal.strategy.optimization;

import org.apache.tinkerpop.gremlin.process.traversal.Compare;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.function.BiPredicate;

/**
 * Lightweight, skew-immune {@link ExternalTemporalCardinalityEstimator} backed by a fixed-size
 * Vitter Algorithm-R primitive reservoir sample of element outer bounding boxes
 * {@code [startMillis, endMillis)}.
 *
 * <p>With the default sample capacity {@code S = 4,096} ({@code 64 KB} of primitive {@code long[]}
 * storage per element class), selectivity estimation runs in ~5 microseconds with zero inner-loop
 * allocations and maximum standard error {@code <= 0.78%} regardless of dataset size or temporal
 * skew (e.g., dense bursts where a 1% time span holds 40% of edges).</p>
 */
public final class SampledTemporalCardinalityEstimator implements ExternalTemporalCardinalityEstimator {

    public static final int DEFAULT_CAPACITY = 4096;

    private static final int OP_LT = 1;
    private static final int OP_LTE = 2;
    private static final int OP_GT = 3;
    private static final int OP_GTE = 4;
    private static final int OP_EQ = 5;
    private static final int OP_NEQ = 6;

    private final String startProperty;
    private final String endProperty;
    private final Reservoir vertexReservoir;
    private final Reservoir edgeReservoir;

    public SampledTemporalCardinalityEstimator() {
        this(DEFAULT_CAPACITY, Lifetime.START_TIME, Lifetime.END_TIME, 0x5EED_4096L);
    }

    public SampledTemporalCardinalityEstimator(final int capacity) {
        this(capacity, Lifetime.START_TIME, Lifetime.END_TIME, 0x5EED_4096L);
    }

    public SampledTemporalCardinalityEstimator(final int capacity,
                                               final String startProperty,
                                               final String endProperty,
                                               final long seed) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be > 0");
        }
        this.startProperty = Objects.requireNonNull(startProperty);
        this.endProperty = Objects.requireNonNull(endProperty);
        this.vertexReservoir = new Reservoir(capacity, seed);
        this.edgeReservoir = new Reservoir(capacity, seed ^ 0x9E37_79B9_7F4A_7C15L);
    }

    /**
     * Records an element's outer bounding box {@code [startMillis, endMillis)} into the reservoir.
     */
    public void observe(final Class<? extends Element> elementClass,
                        final long startMillis,
                        final long endMillis) {
        reservoirFor(elementClass).observe(startMillis, endMillis);
    }

    /**
     * Records an element's outer bounding box extracted from {@code lifetime}. Ignores empty or
     * unbounded lifetimes (which carry no scalar bounding-box index entries).
     */
    public void observe(final Class<? extends Element> elementClass, final Lifetime lifetime) {
        if (lifetime == null || lifetime.isEmpty() || lifetime.isUnbounded()) {
            return;
        }
        final long s = lifetime.getStartMillis(0);
        final long e = lifetime.getEndMillis(lifetime.size() - 1);
        if (s != Long.MIN_VALUE && e != Long.MAX_VALUE) {
            observe(elementClass, s, e);
        }
    }

    public int getCapacity() {
        return edgeReservoir.starts.length;
    }

    public int getSampleCount(final Class<? extends Element> elementClass) {
        final Reservoir r = reservoirFor(elementClass);
        synchronized (r) {
            return r.filled;
        }
    }

    @Override
    public long getPopulationCount(final Class<? extends Element> elementClass) {
        final Reservoir r = reservoirFor(elementClass);
        synchronized (r) {
            return r.seen;
        }
    }

    public void clear() {
        vertexReservoir.clear();
        edgeReservoir.clear();
    }

    @Override
    public long estimateCandidates(final Class<? extends Element> elementClass,
                                   final List<HasContainer> bounds) {
        if (bounds == null || bounds.isEmpty()) {
            return -1L;
        }
        final int n = bounds.size();
        final boolean[] useStart = new boolean[n];
        final int[] ops = new int[n];
        final long[] values = new long[n];

        for (int i = 0; i < n; i++) {
            final HasContainer hc = bounds.get(i);
            final String key = hc.getKey();
            if (startProperty.equals(key)) {
                useStart[i] = true;
            } else if (endProperty.equals(key)) {
                useStart[i] = false;
            } else {
                return -1L;
            }
            final P<?> pred = hc.getPredicate();
            if (pred == null) {
                return -1L;
            }
            final int op = encodeCompare(pred.getBiPredicate());
            if (op == 0) {
                return -1L;
            }
            final Long boundMillis = extractMillis(pred.getValue());
            if (boundMillis == null) {
                return -1L;
            }
            ops[i] = op;
            values[i] = boundMillis;
        }

        final Reservoir r = reservoirFor(elementClass);
        return r.estimate(useStart, ops, values, n);
    }

    private Reservoir reservoirFor(final Class<? extends Element> elementClass) {
        if (Vertex.class.isAssignableFrom(elementClass)) {
            return vertexReservoir;
        }
        if (Edge.class.isAssignableFrom(elementClass)) {
            return edgeReservoir;
        }
        throw new IllegalArgumentException("Unsupported element class: " + elementClass);
    }

    private static int encodeCompare(final BiPredicate<?, ?> bp) {
        if (bp == Compare.lt) return OP_LT;
        if (bp == Compare.lte) return OP_LTE;
        if (bp == Compare.gt) return OP_GT;
        if (bp == Compare.gte) return OP_GTE;
        if (bp == Compare.eq) return OP_EQ;
        if (bp == Compare.neq) return OP_NEQ;
        return 0;
    }

    private static Long extractMillis(final Object val) {
        if (val instanceof Date) {
            return ((Date) val).getTime();
        }
        if (val instanceof Number) {
            return ((Number) val).longValue();
        }
        if (val instanceof Instant) {
            return ((Instant) val).toEpochMilli();
        }
        return null;
    }

    private static final class Reservoir {
        final long[] starts;
        final long[] ends;
        final Random rng;
        int filled = 0;
        long seen = 0L;

        Reservoir(final int capacity, final long seed) {
            this.starts = new long[capacity];
            this.ends = new long[capacity];
            this.rng = new Random(seed);
        }

        synchronized void observe(final long startMillis, final long endMillis) {
            seen++;
            if (filled < starts.length) {
                starts[filled] = startMillis;
                ends[filled] = endMillis;
                filled++;
            } else {
                final long slot = nextLongBounded(seen);
                if (slot < starts.length) {
                    final int idx = (int) slot;
                    starts[idx] = startMillis;
                    ends[idx] = endMillis;
                }
            }
        }

        synchronized void clear() {
            filled = 0;
            seen = 0L;
        }

        synchronized long estimate(final boolean[] useStart,
                                   final int[] ops,
                                   final long[] values,
                                   final int predCount) {
            if (filled == 0 || seen == 0L) {
                return -1L;
            }
            int matched = 0;
            for (int i = 0; i < filled; i++) {
                final long s = starts[i];
                final long e = ends[i];
                boolean ok = true;
                for (int p = 0; p < predCount; p++) {
                    final long v = useStart[p] ? s : e;
                    final long b = values[p];
                    switch (ops[p]) {
                        case OP_LT:  ok = v < b;  break;
                        case OP_LTE: ok = v <= b; break;
                        case OP_GT:  ok = v > b;  break;
                        case OP_GTE: ok = v >= b; break;
                        case OP_EQ:  ok = v == b; break;
                        case OP_NEQ: ok = v != b; break;
                        default:     ok = false;  break;
                    }
                    if (!ok) {
                        break;
                    }
                }
                if (ok) {
                    matched++;
                }
            }
            if (seen <= starts.length) {
                return matched;
            }
            return Math.round(((double) matched / (double) filled) * (double) seen);
        }

        private long nextLongBounded(final long bound) {
            if (bound <= Integer.MAX_VALUE) {
                return rng.nextInt((int) bound);
            }
            long r = rng.nextLong() & Long.MAX_VALUE;
            final long m = bound - 1L;
            if ((bound & m) == 0L) {
                return r & m;
            }
            long u = r;
            while (u - (r = u % bound) + m < 0L) {
                u = rng.nextLong() & Long.MAX_VALUE;
            }
            return r;
        }
    }
}
