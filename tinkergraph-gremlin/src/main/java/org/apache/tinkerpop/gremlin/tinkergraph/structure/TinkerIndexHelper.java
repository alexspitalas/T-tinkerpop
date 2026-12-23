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

import java.util.Collections;
import java.util.List;

public final class TinkerIndexHelper {

    private TinkerIndexHelper() {
    }

    public static List<TinkerVertex> queryVertexIndex(final AbstractTinkerGraph graph, final String key, final java.util.function.BiPredicate predicate, final Object value) {
        return queryVertexIndex(graph, key, predicate, value, org.apache.tinkerpop.gremlin.process.traversal.Temporal.Quantifier.ALL);
    }

    public static List<TinkerVertex> queryVertexIndex(final AbstractTinkerGraph graph, final String key,
                                                      final java.util.function.BiPredicate predicate, final Object value,
                                                      final org.apache.tinkerpop.gremlin.process.traversal.Temporal.Quantifier quantifier) {
        if (graph.vertexIndex == null) return Collections.emptyList();
        if (graph.vertexIndex instanceof TemporalIndex) {
            return ((TemporalIndex<TinkerVertex>) graph.vertexIndex).getTemporal(key, predicate, value, quantifier);
        }
        return graph.vertexIndex.get(key, value);
    }

    public static List<TinkerEdge> queryEdgeIndex(final AbstractTinkerGraph graph, final String key, final java.util.function.BiPredicate predicate, final Object value) {
        return queryEdgeIndex(graph, key, predicate, value, org.apache.tinkerpop.gremlin.process.traversal.Temporal.Quantifier.ALL);
    }

    public static List<TinkerEdge> queryEdgeIndex(final AbstractTinkerGraph graph, final String key,
                                                  final java.util.function.BiPredicate predicate, final Object value,
                                                  final org.apache.tinkerpop.gremlin.process.traversal.Temporal.Quantifier quantifier) {
        if (graph.edgeIndex == null) return Collections.emptyList();
        if (graph.edgeIndex instanceof TemporalIndex) {
            return ((TemporalIndex<TinkerEdge>) graph.edgeIndex).getTemporal(key, predicate, value, quantifier);
        }
        return graph.edgeIndex.get(key, value);
    }

    public static List<TinkerVertex> queryVertexConvexIndex(final AbstractTinkerGraph graph, final String key,
                                                            final org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedIntervalRelation intervalRelation,
                                                            final Object value) {
        return queryVertexConvexIndex(graph, key, intervalRelation, value, org.apache.tinkerpop.gremlin.process.traversal.Temporal.Quantifier.ALL);
    }

    public static List<TinkerVertex> queryVertexConvexIndex(final AbstractTinkerGraph graph, final String key,
                                                            final org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedIntervalRelation intervalRelation,
                                                            final Object value,
                                                            final org.apache.tinkerpop.gremlin.process.traversal.Temporal.Quantifier quantifier) {
        if (graph.vertexIndex instanceof TemporalIndex) {
            return ((TemporalIndex<TinkerVertex>) graph.vertexIndex).getTemporalConvex(key, intervalRelation, value, quantifier);
        }
        return Collections.emptyList();
    }

    public static List<TinkerEdge> queryEdgeConvexIndex(final AbstractTinkerGraph graph, final String key,
                                                        final org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedIntervalRelation intervalRelation,
                                                        final Object value) {
        return queryEdgeConvexIndex(graph, key, intervalRelation, value, org.apache.tinkerpop.gremlin.process.traversal.Temporal.Quantifier.ALL);
    }

    public static List<TinkerEdge> queryEdgeConvexIndex(final AbstractTinkerGraph graph, final String key,
                                                        final org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedIntervalRelation intervalRelation,
                                                        final Object value,
                                                        final org.apache.tinkerpop.gremlin.process.traversal.Temporal.Quantifier quantifier) {
        if (graph.edgeIndex instanceof TemporalIndex) {
            return ((TemporalIndex<TinkerEdge>) graph.edgeIndex).getTemporalConvex(key, intervalRelation, value, quantifier);
        }
        return Collections.emptyList();
    }

    public static int estimateTemporalCandidateCount(final AbstractTinkerGraph graph,
                                                     final Class<? extends org.apache.tinkerpop.gremlin.structure.Element> elementClass,
                                                     final String key,
                                                     final java.util.function.BiPredicate<?, ?> predicate,
                                                     final Object value) {
        return estimateTemporalCandidateCount(graph, elementClass, key, predicate, value,
                org.apache.tinkerpop.gremlin.process.traversal.Temporal.Quantifier.ALL);
    }

    public static int estimateTemporalCandidateCount(final AbstractTinkerGraph graph,
                                                     final Class<? extends org.apache.tinkerpop.gremlin.structure.Element> elementClass,
                                                     final String key,
                                                     final java.util.function.BiPredicate<?, ?> predicate,
                                                     final Object value,
                                                     final org.apache.tinkerpop.gremlin.process.traversal.Temporal.Quantifier quantifier) {
        final Object index = org.apache.tinkerpop.gremlin.structure.Vertex.class.isAssignableFrom(elementClass)
                ? graph.vertexIndex : graph.edgeIndex;
        if (index instanceof TemporalIndex) {
            return ((TemporalIndex<?>) index).estimateTemporalCandidateCount(key, predicate, value, quantifier);
        }
        return -1;
    }

    public static int estimateTemporalConvexCandidateCount(final AbstractTinkerGraph graph,
                                                           final Class<? extends org.apache.tinkerpop.gremlin.structure.Element> elementClass,
                                                           final String key,
                                                           final org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedIntervalRelation intervalRelation,
                                                           final Object value) {
        return estimateTemporalConvexCandidateCount(graph, elementClass, key, intervalRelation, value,
                org.apache.tinkerpop.gremlin.process.traversal.Temporal.Quantifier.ALL);
    }

    public static int estimateTemporalConvexCandidateCount(final AbstractTinkerGraph graph,
                                                           final Class<? extends org.apache.tinkerpop.gremlin.structure.Element> elementClass,
                                                           final String key,
                                                           final org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedIntervalRelation intervalRelation,
                                                           final Object value,
                                                           final org.apache.tinkerpop.gremlin.process.traversal.Temporal.Quantifier quantifier) {
        final Object index = org.apache.tinkerpop.gremlin.structure.Vertex.class.isAssignableFrom(elementClass)
                ? graph.vertexIndex : graph.edgeIndex;
        if (index instanceof TemporalIndex) {
            return ((TemporalIndex<?>) index).estimateTemporalConvexCandidateCount(key, intervalRelation, value, quantifier);
        }
        return -1;
    }

    public static int getTemporalIndexedIntervalCount(final AbstractTinkerGraph graph,
                                                      final Class<? extends org.apache.tinkerpop.gremlin.structure.Element> elementClass,
                                                      final String key) {
        final Object index = org.apache.tinkerpop.gremlin.structure.Vertex.class.isAssignableFrom(elementClass)
                ? graph.vertexIndex : graph.edgeIndex;
        if (index instanceof TemporalIndex) {
            return ((TemporalIndex<?>) index).getTotalTemporalIntervalCount(key);
        }
        return -1;
    }

    public static int getTemporalIndexedElementCount(final AbstractTinkerGraph graph,
                                                     final Class<? extends org.apache.tinkerpop.gremlin.structure.Element> elementClass,
                                                     final String key) {
        final Object index = org.apache.tinkerpop.gremlin.structure.Vertex.class.isAssignableFrom(elementClass)
                ? graph.vertexIndex : graph.edgeIndex;
        if (index instanceof TemporalIndex) {
            return ((TemporalIndex<?>) index).getIndexedTemporalElementCount(key);
        }
        return -1;
    }

    public static boolean canQueryTemporallyConvex(final AbstractTinkerGraph graph,
                                                   final Class<? extends org.apache.tinkerpop.gremlin.structure.Element> elementClass,
                                                   final org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedIntervalRelation intervalRelation) {
        final Object index = org.apache.tinkerpop.gremlin.structure.Vertex.class.isAssignableFrom(elementClass)
                ? graph.vertexIndex : graph.edgeIndex;
        return index instanceof TemporalIndex && TemporalIndex.supportsConvex(intervalRelation);
    }

    /**
     * Determines if the index of the given element class can narrow down the candidates of a {@code Temporal}
     * predicate, which is only the case for a {@link TemporalIndex} and a predicate it
     * {@link TemporalIndex#supports supports}.
     */
    public static boolean canQueryTemporally(final AbstractTinkerGraph graph, final Class<? extends org.apache.tinkerpop.gremlin.structure.Element> elementClass,
                                             final java.util.function.BiPredicate<?, ?> predicate) {
        final Object index = org.apache.tinkerpop.gremlin.structure.Vertex.class.isAssignableFrom(elementClass) ?
                graph.vertexIndex : graph.edgeIndex;
        return index instanceof TemporalIndex && TemporalIndex.supports(predicate);
    }

    public static void autoUpdateIndex(final TinkerEdge edge, final String key, final Object newValue, final Object oldValue) {
        final AbstractTinkerGraph graph = (AbstractTinkerGraph) edge.graph();
        if (graph.edgeIndex != null)
            graph.edgeIndex.autoUpdate(key, newValue, oldValue, edge);
    }

    public static void autoUpdateIndex(final TinkerVertex vertex, final String key, final Object newValue, final Object oldValue) {
        final AbstractTinkerGraph graph = (AbstractTinkerGraph) vertex.graph();
        if (graph.vertexIndex != null)
            graph.vertexIndex.autoUpdate(key, newValue, oldValue, vertex);
    }

    public static void autoUpdateLifetimeIndex(final TinkerVertex vertex) {
        final AbstractTinkerGraph graph = (AbstractTinkerGraph) vertex.graph();
        if (graph.vertexIndex instanceof TemporalIndex) {
            ((TemporalIndex<TinkerVertex>) graph.vertexIndex).syncElementLifetime(vertex);
        }
    }

    public static void autoUpdateLifetimeIndex(final TinkerEdge edge) {
        final AbstractTinkerGraph graph = (AbstractTinkerGraph) edge.graph();
        if (graph.edgeIndex instanceof TemporalIndex) {
            ((TemporalIndex<TinkerEdge>) graph.edgeIndex).syncElementLifetime(edge);
        }
    }

    public static void removeElementIndex(final TinkerVertex vertex) {
        final AbstractTinkerGraph graph = (AbstractTinkerGraph) vertex.graph();
        if (graph.vertexIndex != null)
            graph.vertexIndex.removeElement(vertex);
    }

    public static void removeElementIndex(final TinkerEdge edge) {
        final AbstractTinkerGraph graph = (AbstractTinkerGraph) edge.graph();
        if (graph.edgeIndex != null)
            graph.edgeIndex.removeElement(edge);
    }

    public static void removeIndex(final TinkerVertex vertex, final String key, final Object value) {
        final AbstractTinkerGraph graph = (AbstractTinkerGraph) vertex.graph();
        if (graph.vertexIndex != null)
            graph.vertexIndex.remove(key, value, vertex);
    }

    public static void removeIndex(final TinkerEdge edge, final String key, final Object value) {
        final AbstractTinkerGraph graph = (AbstractTinkerGraph) edge.graph();
        if (graph.edgeIndex != null)
            graph.edgeIndex.remove(key, value, edge);
    }

    public static void recordTemporalAllenRead(final AbstractTinkerGraph graph,
                                               final Class<? extends org.apache.tinkerpop.gremlin.structure.Element> elementClass,
                                               final org.apache.tinkerpop.gremlin.process.traversal.Temporal relation,
                                               final Object referenceTarget) {
        if (!(graph instanceof TinkerTransactionGraph) || relation == null) {
            return;
        }
        final org.apache.tinkerpop.gremlin.structure.temporal.Lifetime queryLifetime;
        try {
            queryLifetime = org.apache.tinkerpop.gremlin.process.traversal.Temporal.extractLifetime(referenceTarget, graph);
        } catch (final RuntimeException ignored) {
            return;
        }
        if (queryLifetime == null || queryLifetime.isEmpty()) {
            return;
        }
        graph.tx().readWrite();
        ((TinkerTransaction) graph.tx()).recordTemporalRead(elementClass,
                org.apache.tinkerpop.gremlin.structure.temporal.Lifetime.TEMPORAL_INTERVALS,
                lt -> relation.test(lt, queryLifetime, org.apache.tinkerpop.gremlin.process.traversal.Temporal.Quantifier.ALL)
                        || relation.test(lt, queryLifetime, org.apache.tinkerpop.gremlin.process.traversal.Temporal.Quantifier.ANY));
    }

    public static void recordTemporalHasRead(final AbstractTinkerGraph graph,
                                             final Class<? extends org.apache.tinkerpop.gremlin.structure.Element> elementClass,
                                             final String key,
                                             final org.apache.tinkerpop.gremlin.process.traversal.TemporalP predicate) {
        if (!(graph instanceof TinkerTransactionGraph) || predicate == null || key == null) {
            return;
        }
        graph.tx().readWrite();
        ((TinkerTransaction) graph.tx()).recordTemporalRead(elementClass, key, lt -> predicate.test(lt, graph));
    }
}
