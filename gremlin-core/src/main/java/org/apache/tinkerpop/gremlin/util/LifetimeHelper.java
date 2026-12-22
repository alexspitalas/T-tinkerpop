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
package org.apache.tinkerpop.gremlin.util;

import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.VertexProperty;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;
import org.apache.tinkerpop.gremlin.structure.temporal.TemporalElement;
import org.apache.tinkerpop.gremlin.structure.util.wrapped.WrappedEdge;

import java.util.Date;
import java.util.Optional;

public final class LifetimeHelper {

    private LifetimeHelper() {
    }

    public static boolean isAliveAt(final Element element, final Object instant) {
        return isAliveDuring(element, Lifetime.from(instant, instant));
    }

    /**
     * Returns {@code true} if the element is alive during the given window under
     * half-open {@code [start, end)} semantics (or exact instant equality for point
     * intervals {@code [t, t]}).
     * Edges are alive only when both incident vertices are also alive during the
     * window.
     */
    public static boolean isAliveDuring(final Element element, final Lifetime window) {
        if (window == null || window.isEmpty())
            return false;
        if (!isElementAlive(element, window))
            return false;

        final Element base = Lifetime.unwrapElement(element);
        if (base != element && !(element instanceof TemporalElement) && !isElementAlive(base, window))
            return false;

        if (base instanceof Edge) {
            final Edge edge = (Edge) base;
            return isAliveDuring(edge.outVertex(), window)
                    && isAliveDuring(edge.inVertex(), window);
        }

        if (base instanceof VertexProperty) {
            final Vertex parent = ((VertexProperty<?>) base).element();
            return parent == null || isAliveDuring(parent, window);
        }

        return true;
    }

    /**
     * Returns {@code true} if the element itself (including any active temporal decorator scope,
     * without recursively re-checking incident endpoints) is alive during {@code window}.
     */
    public static boolean isElementAlive(final Element element, final Lifetime window) {
        if (window == null || window.isEmpty())
            return false;
        if (element instanceof TemporalElement) {
            final Lifetime lt = ((TemporalElement) element).getLifetime();
            if (lt != null) {
                if (!lt.isUnbounded() && !intersects(lt, window)) {
                    return false;
                }
            }
            final Element base = Lifetime.unwrapElement(element);
            if (base != element) {
                final Lifetime baseLt = Lifetime.getLifetimeFromProperties(base);
                return baseLt.isUnbounded() || intersects(baseLt, window);
            }
            return true;
        }
        final Lifetime lt = Lifetime.getLifetimeFromProperties(element);
        return lt.isUnbounded() || intersects(lt, window);
    }

    /**
     * Returns {@code true} if the lifetimes intersect under half-open {@code [start, end)}
     * semantics (with point intervals {@code [t, t]} intersecting an interval when {@code start <= t < end}
     * or another point when {@code t1 == t2}). Abutting half-open intervals do not intersect.
     */
    public static boolean intersects(final Lifetime left, final Lifetime right) {
        return left.intersects(right);
    }

    /**
     * Returns the half-open intersection of two lifetimes, or
     * {@link Optional#empty()} when they are disjoint.
     */
    public static Optional<Lifetime> intersection(final Lifetime left, final Lifetime right) {
        Lifetime intersect = left.intersection(right);
        if (intersect.isEmpty())
            return Optional.empty();
        return Optional.of(intersect);
    }

    /**
     * Resolves the effective {@link Lifetime} of an element during a traversal by intersecting its persisted
     * lifetime from properties with its incident vertex lifetime(s) (for edges and vertex properties) and any
     * active temporal decorator scope (from {@code atTime()} or {@code window()}).
     */
    public static Lifetime resolveEffectiveLifetime(final Element element) {
        final Element base = Lifetime.unwrapElement(element);
        Lifetime effective = Lifetime.getLifetimeFromProperties(base);

        if (base instanceof Edge && !effective.isEmpty()) {
            final Edge edge = (Edge) base;
            final Vertex outV = edge.outVertex();
            if (outV != null) {
                final Lifetime outLt = Lifetime.getLifetimeFromProperties(outV);
                if (!outLt.isUnbounded()) {
                    effective = effective.intersection(outLt);
                }
            }
            if (!effective.isEmpty()) {
                final Vertex inV = edge.inVertex();
                if (inV != null && !inV.equals(outV)) {
                    final Lifetime inLt = Lifetime.getLifetimeFromProperties(inV);
                    if (!inLt.isUnbounded()) {
                        effective = effective.intersection(inLt);
                    }
                }
            }
        } else if (base instanceof VertexProperty && !effective.isEmpty()) {
            final Vertex parent = ((VertexProperty<?>) base).element();
            if (parent != null) {
                final Lifetime parentLt = Lifetime.getLifetimeFromProperties(parent);
                if (!parentLt.isUnbounded()) {
                    effective = effective.intersection(parentLt);
                }
            }
        }

        if (!effective.isEmpty()) {
            final Element unwrappedTemporal = Lifetime.unwrapTemporalElement(element);
            if (element != unwrappedTemporal && element instanceof TemporalElement) {
                final Lifetime contextWindow = ((TemporalElement) element).getLifetime();
                if (contextWindow != null) {
                    effective = effective.intersection(contextWindow);
                }
            }
        }
        return effective;
    }

    /**
     * Returns {@code true} if the edge has no bounded temporal event intervals of its own (either untimed or
     * explicitly {@link Lifetime#UNBOUNDED}), meaning it acts as a static structural link continuously traversable
     * at any instant within its resolved effective lifetime.
     */
    public static boolean isStaticEdge(final Edge edge) {
        if (edge == null) {
            return false;
        }
        final Element base = Lifetime.unwrapElement(edge);
        return Lifetime.getLifetimeFromProperties(base).isUnbounded();
    }

    /**
     * Returns the greatest discrete millisecond instant contained in an interval {@code [start, end)} under
     * half-open semantics (with {@code [t, t]} representing instant {@code t} and {@link Lifetime#UNBOUNDED}
     * spanning {@code [MIN_MILLIS, MAX_MILLIS]}).
     */
    public static long intervalMaxInstant(final long start, final long end) {
        if (start == end) {
            return start;
        }
        if (start <= Lifetime.MIN_MILLIS && end >= Lifetime.MAX_MILLIS) {
            return Lifetime.MAX_MILLIS;
        }
        return end - 1L;
    }

    /**
     * Binary search for the index of the first interval in {@code lifetime} containing at least one valid instant
     * {@code >= time}, or {@code -1} if none exists.
     */
    public static int findFirstInstantIntervalAtOrAfter(final Lifetime lifetime, final long time) {
        final long[] raw = lifetime.getRawIntervals();
        final int n = raw.length >>> 1;
        if (n == 0) {
            return -1;
        }
        int low = 0;
        int high = n - 1;
        int result = -1;
        while (low <= high) {
            final int mid = (low + high) >>> 1;
            final long maxInst = intervalMaxInstant(raw[mid << 1], raw[(mid << 1) + 1]);
            if (maxInst >= time) {
                result = mid;
                high = mid - 1;
            } else {
                low = mid + 1;
            }
        }
        return result;
    }

    /**
     * Binary search for the index of the last interval in {@code lifetime} containing at least one valid instant
     * {@code <= time}, or {@code -1} if none exists.
     */
    public static int findLastInstantIntervalAtOrBefore(final Lifetime lifetime, final long time) {
        final long[] raw = lifetime.getRawIntervals();
        final int n = raw.length >>> 1;
        if (n == 0) {
            return -1;
        }
        int low = 0;
        int high = n - 1;
        int result = -1;
        while (low <= high) {
            final int mid = (low + high) >>> 1;
            if (raw[mid << 1] <= time) {
                result = mid;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return result;
    }

    /**
     * Returns {@code true} when at least one interval of {@code previous} ends before or exactly when
     * an interval of {@code current} starts.
     */
    public static boolean isSequential(final Lifetime previous, final Lifetime current) {
        if (previous.isEmpty() || current.isEmpty())
            return false;
        return previous.getEndMillis(0) <= current.getStartMillis(current.getIntervalCount() - 1);
    }

    private static Edge unwrapEdge(final Edge edge) {
        Edge current = edge;
        while (current instanceof WrappedEdge) {
            final Object baseEdge = ((WrappedEdge<?>) current).getBaseEdge();
            if (!(baseEdge instanceof Edge) || baseEdge == current)
                return current;
            current = (Edge) baseEdge;
        }
        return current;
    }

}
