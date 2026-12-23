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
package org.apache.tinkerpop.gremlin.process.traversal.step.map;

import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.step.Configuring;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.Parameters;
import org.apache.tinkerpop.gremlin.structure.Direction;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Graph;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;
import org.apache.tinkerpop.gremlin.structure.temporal.TemporalElement;
import org.apache.tinkerpop.gremlin.structure.util.CloseableIterator;
import org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalPathTarget;
import org.apache.tinkerpop.gremlin.util.LifetimeHelper;

import java.util.*;

public class TemporalBfsStep extends ScalarMapStep<Vertex, Map<Vertex, Long>> implements Configuring, org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent {

    private static final int EXTERNAL_FRONTIER_BATCH_SIZE = 256;

    private Parameters parameters = new Parameters();
    private TemporalPathTarget target;
    private Direction direction;
    private String[] edgeLabels;
    private long initialTime;

    public TemporalBfsStep(final Traversal.Admin traversal, final long initialTime, final TemporalPathTarget target, final Direction direction, final String... edgeLabels) {
        super(traversal);
        if (null == target)
            throw new IllegalArgumentException("TemporalPathTarget cannot be null");
        if (null == direction)
            throw new IllegalArgumentException("Direction cannot be null");
        this.initialTime = initialTime;
        this.target = target;
        this.direction = direction;
        this.edgeLabels = edgeLabels == null ? new String[0] : edgeLabels;
    }

    @Override
    public Parameters getParameters() {
        return this.parameters;
    }

    @Override
    public void configure(final Object... keyValues) {
        this.parameters.set(this, keyValues);
    }

    @Override
    protected Map<Vertex, Long> map(final Traverser.Admin<Vertex> traverser) {
        if (!(traverser.get() instanceof Vertex))
            throw new IllegalArgumentException("tbfs() can only be applied to vertex traversers");
        final Vertex source = traverser.get();
        final Map<Object, Long> gamma = new HashMap<>();
        final Map<Object, Long> causalTime = new HashMap<>();
        final Queue<Vertex> queue = new ArrayDeque<>();
        final Set<Object> inQueue = new HashSet<>();
        
        final Object sourceId = source.id();
        gamma.put(sourceId, this.initialTime);
        causalTime.put(sourceId, this.initialTime);
        queue.add(source);
        inQueue.add(sourceId);
        
        final Set<Vertex> reachable = new LinkedHashSet<>();

        if (shouldBatchExternalFrontier()) {
            runFrontierBatchedBfs(source, gamma, causalTime, queue, inQueue, reachable);
            final Map<Vertex, Long> resultMap = new HashMap<>();
            for (final Vertex v : reachable) {
                resultMap.put(v, gamma.get(v.id()));
            }
            return resultMap;
        }

        if (target == TemporalPathTarget.EARLIEST_ARRIVAL || target == TemporalPathTarget.EARLIEST_DEPARTURE) {
            // Forward BFS
            while (!queue.isEmpty()) {
                Vertex u = queue.poll();
                inQueue.remove(u.id());
                long currentTime = causalTime.get(u.id());
                
                final Iterator<Edge> edges = u.edges(this.direction, this.edgeLabels);
                try {
                    while (edges.hasNext()) {
                        Edge e = edges.next();
                        Lifetime lifetime = resolveEdgeLifetime(e);
                        if (lifetime.isEmpty()) continue;

                        // Multi-interval sweep: find the first valid interval (or instant on a static edge) after currentTime
                        final boolean isStatic = org.apache.tinkerpop.gremlin.util.LifetimeHelper.isStaticEdge(e);
                        final int optimalIdx = isStatic
                                ? org.apache.tinkerpop.gremlin.util.LifetimeHelper.findFirstInstantIntervalAtOrAfter(lifetime, currentTime)
                                : lifetime.getFirstIntervalIndexStartingAfter(currentTime);
                        if (optimalIdx >= 0) {
                            final long bestStart;
                            final long bestEnd;
                            if (isStatic) {
                                final long instant = Math.max(currentTime, lifetime.getStartMillis(optimalIdx));
                                bestStart = instant;
                                bestEnd = instant;
                            } else {
                                bestStart = lifetime.getStartMillis(optimalIdx);
                                bestEnd = lifetime.getEndMillis(optimalIdx);
                            }
                            Vertex nextVertex = direction == Direction.OUT ? e.inVertex() : (direction == Direction.IN ? e.outVertex() : (u.equals(e.outVertex()) ? e.inVertex() : e.outVertex()));
                            Object nextId = nextVertex.id();

                            final boolean isNotSource = !nextId.equals(sourceId);
                            if (target == TemporalPathTarget.EARLIEST_ARRIVAL) {
                                final Long prevGamma = gamma.get(nextId);
                                if (prevGamma == null || bestEnd < prevGamma) {
                                    gamma.put(nextId, bestEnd);
                                    causalTime.put(nextId, bestEnd);
                                    if (inQueue.add(nextId)) {
                                        queue.add(nextVertex);
                                    }
                                    if (isNotSource) reachable.add(nextVertex);
                                }
                            } else if (target == TemporalPathTarget.EARLIEST_DEPARTURE) {
                                final Long prevGamma = gamma.get(nextId);
                                if (prevGamma == null || bestStart < prevGamma) {
                                    gamma.put(nextId, bestStart);
                                    if (isNotSource) reachable.add(nextVertex);
                                }
                                final Long prevCausal = causalTime.get(nextId);
                                if (prevCausal == null || bestEnd < prevCausal) {
                                    causalTime.put(nextId, bestEnd);
                                    if (inQueue.add(nextId)) {
                                        queue.add(nextVertex);
                                    }
                                    if (isNotSource) reachable.add(nextVertex);
                                }
                            }
                        }
                    }
                } finally {
                    CloseableIterator.closeIterator(edges);
                }
            }
        } else {
            // Backward BFS (Latest Departure / Latest Arrival)
            // Initial time is treated as a deadline.
            while (!queue.isEmpty()) {
                Vertex u = queue.poll();
                inQueue.remove(u.id());
                long currentTime = causalTime.get(u.id());
                
                final Iterator<Edge> edges = u.edges(this.direction, this.edgeLabels);
                try {
                    while (edges.hasNext()) {
                        Edge e = edges.next();
                        Lifetime lifetime = resolveEdgeLifetime(e);
                        if (lifetime.isEmpty()) continue;

                        // Multi-interval sweep backwards: find the last valid interval (or instant on a static edge) at or before currentTime
                        final boolean isStatic = org.apache.tinkerpop.gremlin.util.LifetimeHelper.isStaticEdge(e);
                        final int optimalIdx = isStatic
                                ? org.apache.tinkerpop.gremlin.util.LifetimeHelper.findLastInstantIntervalAtOrBefore(lifetime, currentTime)
                                : lifetime.getLastIntervalIndexEndingBefore(currentTime);
                        if (optimalIdx >= 0) {
                            final long bestStart;
                            final long bestEnd;
                            if (isStatic) {
                                final long maxInst = org.apache.tinkerpop.gremlin.util.LifetimeHelper.intervalMaxInstant(
                                        lifetime.getStartMillis(optimalIdx), lifetime.getEndMillis(optimalIdx));
                                final long instant = Math.min(currentTime, maxInst);
                                bestStart = instant;
                                bestEnd = instant;
                            } else {
                                bestStart = lifetime.getStartMillis(optimalIdx);
                                bestEnd = lifetime.getEndMillis(optimalIdx);
                            }
                            Vertex nextVertex = direction == Direction.OUT ? e.inVertex() : (direction == Direction.IN ? e.outVertex() : (u.equals(e.outVertex()) ? e.inVertex() : e.outVertex()));
                            Object nextId = nextVertex.id();

                            final boolean isNotSource = !nextId.equals(sourceId);
                            if (target == TemporalPathTarget.LATEST_DEPARTURE) {
                                final Long prevGamma = gamma.get(nextId);
                                if (prevGamma == null || bestStart > prevGamma) {
                                    gamma.put(nextId, bestStart);
                                    causalTime.put(nextId, bestStart);
                                    if (inQueue.add(nextId)) {
                                        queue.add(nextVertex);
                                    }
                                    if (isNotSource) reachable.add(nextVertex);
                                }
                            } else if (target == TemporalPathTarget.LATEST_ARRIVAL) {
                                final Long prevGamma = gamma.get(nextId);
                                if (prevGamma == null || bestEnd > prevGamma) {
                                    gamma.put(nextId, bestEnd);
                                    if (isNotSource) reachable.add(nextVertex);
                                }
                                final Long prevCausal = causalTime.get(nextId);
                                if (prevCausal == null || bestStart > prevCausal) {
                                    causalTime.put(nextId, bestStart);
                                    if (inQueue.add(nextId)) {
                                        queue.add(nextVertex);
                                    }
                                    if (isNotSource) reachable.add(nextVertex);
                                }
                            }
                        }
                    }
                } finally {
                    CloseableIterator.closeIterator(edges);
                }
            }
        }
        
        Map<Vertex, Long> resultMap = new HashMap<>();
        for (Vertex v : reachable) {
            resultMap.put(v, gamma.get(v.id()));
        }
        return resultMap;
    }

    private static Lifetime resolveEdgeLifetime(final Edge edge) {
        return org.apache.tinkerpop.gremlin.util.LifetimeHelper.resolveEffectiveLifetime(edge);
    }

    /**
     * Enables frontier-batched multi-query adjacency and endpoint-lifetime prefetching on external
     * persistent storage providers (e.g., JanusGraph over Cassandra/BerkeleyDB), while keeping the
     * zero-overhead direct pointer adjacency loop on in-memory TinkerGraph.
     */
    private boolean shouldBatchExternalFrontier() {
        if ("false".equalsIgnoreCase(System.getProperty("tinkerpop.tbfs.batched"))) {
            return false;
        }
        final Optional<Graph> graphOpt = this.getTraversal().getGraph();
        if (!graphOpt.isPresent()) {
            return false;
        }
        final String className = graphOpt.get().getClass().getName();
        return !className.startsWith("org.apache.tinkerpop.gremlin.tinkergraph.")
                && !className.startsWith("org.apache.tinkerpop.gremlin.structure.util.empty.");
    }

    private void runFrontierBatchedBfs(final Vertex source,
                                       final Map<Object, Long> gamma,
                                       final Map<Object, Long> causalTime,
                                       final Queue<Vertex> queue,
                                       final Set<Object> inQueue,
                                       final Set<Vertex> reachable) {
        final Graph graph = this.getTraversal().getGraph().get();
        final GraphTraversalSource g = graph.traversal();
        final Object sourceId = source.id();
        final boolean forward = (target == TemporalPathTarget.EARLIEST_ARRIVAL
                || target == TemporalPathTarget.EARLIEST_DEPARTURE);
        final Lifetime contextWindow = (source instanceof TemporalElement)
                ? ((TemporalElement) source).getLifetime() : null;
        final Map<Object, Lifetime> vertexLtCache = new HashMap<>();
        final Vertex baseSource = (Vertex) Lifetime.unwrapElement(source);
        vertexLtCache.put(sourceId, Lifetime.getLifetimeFromProperties(baseSource));

        while (!queue.isEmpty()) {
            final int batchCount = Math.min(EXTERNAL_FRONTIER_BATCH_SIZE, queue.size());
            final Object[] batchVertices = new Object[batchCount];
            final Map<Object, Long> batchTimes = new HashMap<>(batchCount * 2);
            for (int i = 0; i < batchCount; i++) {
                final Vertex u = queue.poll();
                final Object uId = u.id();
                inQueue.remove(uId);
                batchVertices[i] = Lifetime.unwrapElement(u);
                batchTimes.put(uId, causalTime.get(uId));
            }

            // Storage-agnostic batched adjacency fetch (triggers provider multi-query batching, e.g. JanusGraphMultiQueryStep)
            final List<Edge> batchEdges;
            if (this.direction == Direction.OUT) {
                batchEdges = g.V(batchVertices).outE(this.edgeLabels).toList();
            } else if (this.direction == Direction.IN) {
                batchEdges = g.V(batchVertices).inE(this.edgeLabels).toList();
            } else {
                batchEdges = g.V(batchVertices).bothE(this.edgeLabels).toList();
            }
            if (batchEdges.isEmpty()) {
                continue;
            }

            // Batch-warm temporal properties on newly encountered endpoint vertices in one multi-query
            final Map<Object, Vertex> uncachedMap = new LinkedHashMap<>();
            for (final Edge e : batchEdges) {
                final Vertex ov = e.outVertex();
                if (!vertexLtCache.containsKey(ov.id())) {
                    uncachedMap.putIfAbsent(ov.id(), ov);
                }
                final Vertex iv = e.inVertex();
                if (!vertexLtCache.containsKey(iv.id())) {
                    uncachedMap.putIfAbsent(iv.id(), iv);
                }
            }
            if (!uncachedMap.isEmpty()) {
                g.V(uncachedMap.values().toArray())
                        .properties(Lifetime.TEMPORAL_INTERVALS, Lifetime.START_TIME, Lifetime.END_TIME)
                        .iterate();
                for (final Map.Entry<Object, Vertex> entry : uncachedMap.entrySet()) {
                    vertexLtCache.put(entry.getKey(), Lifetime.getLifetimeFromProperties(entry.getValue()));
                }
            }

            final Set<Object> seenBothEdges = this.direction == Direction.BOTH ? new HashSet<>(batchEdges.size() * 2) : null;
            for (final Edge e : batchEdges) {
                if (seenBothEdges != null && !seenBothEdges.add(e.id())) {
                    continue;
                }
                final Vertex outV = e.outVertex();
                final Vertex inV = e.inVertex();
                final Lifetime baseEdgeLt = Lifetime.getLifetimeFromProperties(e);
                if (baseEdgeLt.isEmpty()) {
                    continue;
                }
                final boolean isStatic = baseEdgeLt.isUnbounded();
                final Lifetime edgeEff = resolveBatchedEdgeLifetime(baseEdgeLt, outV, inV, vertexLtCache, contextWindow);
                if (edgeEff.isEmpty()) {
                    continue;
                }

                if (this.direction == Direction.OUT) {
                    final Long curTime = batchTimes.get(outV.id());
                    if (curTime != null) {
                        relaxBatchedEdge(curTime, edgeEff, isStatic, inV, sourceId, forward, gamma, causalTime, queue, inQueue, reachable);
                    }
                } else if (this.direction == Direction.IN) {
                    final Long curTime = batchTimes.get(inV.id());
                    if (curTime != null) {
                        relaxBatchedEdge(curTime, edgeEff, isStatic, outV, sourceId, forward, gamma, causalTime, queue, inQueue, reachable);
                    }
                } else {
                    final Long outTime = batchTimes.get(outV.id());
                    if (outTime != null) {
                        relaxBatchedEdge(outTime, edgeEff, isStatic, inV, sourceId, forward, gamma, causalTime, queue, inQueue, reachable);
                    }
                    final Long inTime = batchTimes.get(inV.id());
                    if (inTime != null && !outV.id().equals(inV.id())) {
                        relaxBatchedEdge(inTime, edgeEff, isStatic, outV, sourceId, forward, gamma, causalTime, queue, inQueue, reachable);
                    }
                }
            }
        }
    }

    private static Lifetime resolveBatchedEdgeLifetime(final Lifetime baseEdgeLt,
                                                       final Vertex outV,
                                                       final Vertex inV,
                                                       final Map<Object, Lifetime> vertexLtCache,
                                                       final Lifetime contextWindow) {
        Lifetime effective = baseEdgeLt;
        final Lifetime outLt = vertexLtCache.get(outV.id());
        if (outLt != null && !outLt.isUnbounded()) {
            effective = effective.intersection(outLt);
            if (effective.isEmpty()) {
                return effective;
            }
        }
        if (!inV.id().equals(outV.id())) {
            final Lifetime inLt = vertexLtCache.get(inV.id());
            if (inLt != null && !inLt.isUnbounded()) {
                effective = effective.intersection(inLt);
                if (effective.isEmpty()) {
                    return effective;
                }
            }
        }
        if (contextWindow != null && !contextWindow.isUnbounded()) {
            effective = effective.intersection(contextWindow);
        }
        return effective;
    }

    private void relaxBatchedEdge(final long currentTime,
                                  final Lifetime lifetime,
                                  final boolean isStatic,
                                  final Vertex nextVertex,
                                  final Object sourceId,
                                  final boolean forward,
                                  final Map<Object, Long> gamma,
                                  final Map<Object, Long> causalTime,
                                  final Queue<Vertex> queue,
                                  final Set<Object> inQueue,
                                  final Set<Vertex> reachable) {
        final int optimalIdx;
        if (forward) {
            optimalIdx = isStatic
                    ? LifetimeHelper.findFirstInstantIntervalAtOrAfter(lifetime, currentTime)
                    : lifetime.getFirstIntervalIndexStartingAfter(currentTime);
        } else {
            optimalIdx = isStatic
                    ? LifetimeHelper.findLastInstantIntervalAtOrBefore(lifetime, currentTime)
                    : lifetime.getLastIntervalIndexEndingBefore(currentTime);
        }
        if (optimalIdx < 0) {
            return;
        }
        final long bestStart;
        final long bestEnd;
        if (isStatic) {
            if (forward) {
                final long instant = Math.max(currentTime, lifetime.getStartMillis(optimalIdx));
                bestStart = instant;
                bestEnd = instant;
            } else {
                final long maxInst = LifetimeHelper.intervalMaxInstant(
                        lifetime.getStartMillis(optimalIdx), lifetime.getEndMillis(optimalIdx));
                final long instant = Math.min(currentTime, maxInst);
                bestStart = instant;
                bestEnd = instant;
            }
        } else {
            bestStart = lifetime.getStartMillis(optimalIdx);
            bestEnd = lifetime.getEndMillis(optimalIdx);
        }
        final Object nextId = nextVertex.id();
        final boolean isNotSource = !nextId.equals(sourceId);

        if (target == TemporalPathTarget.EARLIEST_ARRIVAL) {
            final Long prevGamma = gamma.get(nextId);
            if (prevGamma == null || bestEnd < prevGamma) {
                gamma.put(nextId, bestEnd);
                causalTime.put(nextId, bestEnd);
                if (inQueue.add(nextId)) {
                    queue.add(nextVertex);
                }
                if (isNotSource) reachable.add(nextVertex);
            }
        } else if (target == TemporalPathTarget.EARLIEST_DEPARTURE) {
            final Long prevGamma = gamma.get(nextId);
            if (prevGamma == null || bestStart < prevGamma) {
                gamma.put(nextId, bestStart);
                if (isNotSource) reachable.add(nextVertex);
            }
            final Long prevCausal = causalTime.get(nextId);
            if (prevCausal == null || bestEnd < prevCausal) {
                causalTime.put(nextId, bestEnd);
                if (inQueue.add(nextId)) {
                    queue.add(nextVertex);
                }
                if (isNotSource) reachable.add(nextVertex);
            }
        } else if (target == TemporalPathTarget.LATEST_DEPARTURE) {
            final Long prevGamma = gamma.get(nextId);
            if (prevGamma == null || bestStart > prevGamma) {
                gamma.put(nextId, bestStart);
                causalTime.put(nextId, bestStart);
                if (inQueue.add(nextId)) {
                    queue.add(nextVertex);
                }
                if (isNotSource) reachable.add(nextVertex);
            }
        } else if (target == TemporalPathTarget.LATEST_ARRIVAL) {
            final Long prevGamma = gamma.get(nextId);
            if (prevGamma == null || bestEnd > prevGamma) {
                gamma.put(nextId, bestEnd);
                if (isNotSource) reachable.add(nextVertex);
            }
            final Long prevCausal = causalTime.get(nextId);
            if (prevCausal == null || bestStart > prevCausal) {
                causalTime.put(nextId, bestStart);
                if (inQueue.add(nextId)) {
                    queue.add(nextVertex);
                }
                if (isNotSource) reachable.add(nextVertex);
            }
        }
    }

    @Override
    public <S, E> List<Traversal.Admin<S, E>> getLocalChildren() {
        return Collections.emptyList();
    }

    @Override
    public <S, E> List<Traversal.Admin<S, E>> getGlobalChildren() {
        return Collections.emptyList();
    }

    @Override
    public TemporalBfsStep clone() {
        final TemporalBfsStep clone = (TemporalBfsStep) super.clone();
        clone.parameters = this.parameters.clone();
        return clone;
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(super.hashCode(), this.initialTime, this.target, this.direction, this.parameters);
        if (this.edgeLabels != null) {
            result = 31 * result + Arrays.hashCode(this.edgeLabels);
        }
        return result;
    }

    @Override
    public boolean equals(final Object obj) {
        if (this == obj)
            return true;
        if (!(obj instanceof TemporalBfsStep))
            return false;
        if (!super.equals(obj))
            return false;
        final TemporalBfsStep other = (TemporalBfsStep) obj;
        return this.initialTime == other.initialTime
                && this.target == other.target
                && this.direction == other.direction
                && Arrays.equals(this.edgeLabels, other.edgeLabels)
                && Objects.equals(this.parameters, other.parameters);
    }

    @Override
    public String toString() {
        return org.apache.tinkerpop.gremlin.structure.util.StringFactory.stepString(
                this, this.initialTime, this.target, this.direction,
                this.edgeLabels == null ? Collections.emptyList() : Arrays.asList(this.edgeLabels), this.parameters);
    }
}
