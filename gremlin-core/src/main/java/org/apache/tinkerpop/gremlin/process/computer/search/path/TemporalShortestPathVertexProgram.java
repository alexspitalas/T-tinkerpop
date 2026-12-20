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
package org.apache.tinkerpop.gremlin.process.computer.search.path;

import org.apache.commons.configuration2.Configuration;
import org.apache.tinkerpop.gremlin.process.computer.GraphComputer;
import org.apache.tinkerpop.gremlin.process.computer.Memory;
import org.apache.tinkerpop.gremlin.process.computer.MemoryComputeKey;
import org.apache.tinkerpop.gremlin.process.computer.MessageScope;
import org.apache.tinkerpop.gremlin.process.computer.Messenger;
import org.apache.tinkerpop.gremlin.process.computer.VertexComputeKey;
import org.apache.tinkerpop.gremlin.process.computer.VertexProgram;
import org.apache.tinkerpop.gremlin.process.computer.traversal.TraversalVertexProgram;
import org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.ProgramVertexProgramStep;
import org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.VertexProgramStep;
import org.apache.tinkerpop.gremlin.process.computer.util.AbstractVertexProgramBuilder;
import org.apache.tinkerpop.gremlin.process.traversal.Operator;
import org.apache.tinkerpop.gremlin.process.traversal.Path;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.ImmutablePath;
import org.apache.tinkerpop.gremlin.process.traversal.traverser.util.IndexedTraverserSet;
import org.apache.tinkerpop.gremlin.process.traversal.traverser.util.TraverserSet;
import org.apache.tinkerpop.gremlin.process.traversal.util.PureTraversal;
import org.apache.tinkerpop.gremlin.structure.Direction;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.Graph;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.VertexProperty;
import org.apache.tinkerpop.gremlin.structure.util.CloseableIterator;
import org.apache.tinkerpop.gremlin.structure.util.StringFactory;
import org.apache.tinkerpop.gremlin.structure.util.reference.ReferenceFactory;
import org.apache.tinkerpop.gremlin.util.NumberHelper;
import org.javatuples.Pair;
import org.javatuples.Triplet;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;
import org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalPathTarget;

import java.util.function.Function;

/**
 * @author Daniel Kuppitz (http://gremlin.guru)
 */
public class TemporalShortestPathVertexProgram implements VertexProgram<Triplet<Path, Edge, Pair<Long, Long>>> {

    @SuppressWarnings("WeakerAccess")
    public static final String TEMPORAL_PATHS = "gremlin.temporalShortestPathVertexProgram.shortestPaths";

    public static final String SOURCE_VERTEX_FILTER = "gremlin.temporalShortestPathVertexProgram.sourceVertexFilter";
    public static final String TARGET_VERTEX_FILTER = "gremlin.temporalShortestPathVertexProgram.targetVertexFilter";
    public static final String EDGE_TRAVERSAL = "gremlin.temporalShortestPathVertexProgram.edgeTraversal";
    public static final String DISTANCE_TRAVERSAL = "gremlin.temporalShortestPathVertexProgram.distanceTraversal";
    public static final String MAX_DISTANCE = "gremlin.temporalShortestPathVertexProgram.maxDistance";
    public static final String INCLUDE_EDGES = "gremlin.temporalShortestPathVertexProgram.includeEdges";

    public static final String TARGET = "gremlin.temporalShortestPathVertexProgram.target";
    public static final String INITIAL_TIME = "gremlin.temporalShortestPathVertexProgram.initialTime";

    private TemporalPathTarget target = TemporalPathTarget.EARLIEST_ARRIVAL;
    private long initialTime = Lifetime.MIN_MILLIS;


    private static final String STATE = "gremlin.temporalShortestPathVertexProgram.state";
    private static final String PATHS = "gremlin.temporalShortestPathVertexProgram.paths";
    private static final String CAUSAL_TIMES = "gremlin.temporalShortestPathVertexProgram.causalTimes";
    private static final String NEIGHBOR_LIFETIMES = "gremlin.temporalShortestPathVertexProgram.neighborLifetimes";
    private static final String VOTE_TO_HALT = "gremlin.temporalShortestPathVertexProgram.voteToHalt";

    private static final int EXCHANGE_LIFETIMES = -1;
    private static final int SEARCH = 0;
    private static final int COLLECT_PATHS = 1;
    private static final int UPDATE_HALTED_TRAVERSERS = 2;
    private static final int INIT_SEARCH = 3;

    public static final PureTraversal<Vertex, ?> DEFAULT_VERTEX_FILTER_TRAVERSAL = new PureTraversal<>(
            __.<Vertex> identity().asAdmin()); // todo: new IdentityTraversal<>()
    public static final PureTraversal<Vertex, Edge> DEFAULT_EDGE_TRAVERSAL = new PureTraversal<>(__.outE().asAdmin());
    public static final PureTraversal<Edge, Number> DEFAULT_DISTANCE_TRAVERSAL = new PureTraversal<>(
            __.<Edge> start().<Number> constant(1).asAdmin()); // todo: new ConstantTraversal<>(1)

    public static Traversal.Admin<Vertex, Edge> defaultEdgeTraversalFor(final TemporalPathTarget target) {
        final Direction dir = (target == TemporalPathTarget.LATEST_DEPARTURE || target == TemporalPathTarget.LATEST_ARRIVAL)
                ? Direction.IN
                : Direction.OUT;
        return __.<Vertex>toE(dir).asAdmin();
    }

    public static long defaultInitialTimeFor(final TemporalPathTarget target) {
        return (target == TemporalPathTarget.LATEST_DEPARTURE || target == TemporalPathTarget.LATEST_ARRIVAL)
                ? Lifetime.MAX_MILLIS
                : Lifetime.MIN_MILLIS;
    }

    private TraverserSet<Vertex> haltedTraversers;
    private IndexedTraverserSet<Vertex, Vertex> haltedTraversersIndex;
    private PureTraversal<?, ?> traversal;
    private PureTraversal<Vertex, ?> sourceVertexFilterTraversal = DEFAULT_VERTEX_FILTER_TRAVERSAL.clone();
    private PureTraversal<Vertex, ?> targetVertexFilterTraversal = DEFAULT_VERTEX_FILTER_TRAVERSAL.clone();
    private PureTraversal<Vertex, Edge> edgeTraversal = DEFAULT_EDGE_TRAVERSAL.clone();
    private PureTraversal<Edge, Number> distanceTraversal = DEFAULT_DISTANCE_TRAVERSAL.clone();
    private Step<Vertex, Path> programStep;
    private Number maxDistance;
    private boolean distanceEqualsNumberOfHops;
    private boolean includeEdges;
    private boolean standalone;

    private static final Set<VertexComputeKey> VERTEX_COMPUTE_KEYS = new HashSet<>(Arrays.asList(
            VertexComputeKey.of(PATHS, true),
            VertexComputeKey.of(CAUSAL_TIMES, true),
            VertexComputeKey.of(NEIGHBOR_LIFETIMES, true),
            VertexComputeKey.of(TraversalVertexProgram.HALTED_TRAVERSERS, false)));

    private final Set<MemoryComputeKey> memoryComputeKeys = new HashSet<>(Arrays.asList(
            MemoryComputeKey.of(VOTE_TO_HALT, Operator.and, false, true),
            MemoryComputeKey.of(STATE, Operator.assign, true, true)));

    private TemporalShortestPathVertexProgram() {

    }

    @Override
    public void loadState(final Graph graph, final Configuration configuration) {

        if (configuration.containsKey(SOURCE_VERTEX_FILTER))
            this.sourceVertexFilterTraversal = PureTraversal.loadState(configuration, SOURCE_VERTEX_FILTER, graph);

        if (configuration.containsKey(TARGET_VERTEX_FILTER))
            this.targetVertexFilterTraversal = PureTraversal.loadState(configuration, TARGET_VERTEX_FILTER, graph);

        if (configuration.containsKey(EDGE_TRAVERSAL))
            this.edgeTraversal = PureTraversal.loadState(configuration, EDGE_TRAVERSAL, graph);

        if (configuration.containsKey(DISTANCE_TRAVERSAL))
            this.distanceTraversal = PureTraversal.loadState(configuration, DISTANCE_TRAVERSAL, graph);

        if (configuration.containsKey(MAX_DISTANCE))
            this.maxDistance = (Number) configuration.getProperty(MAX_DISTANCE);

        this.distanceEqualsNumberOfHops = this.distanceTraversal.equals(DEFAULT_DISTANCE_TRAVERSAL);
        if (!this.distanceEqualsNumberOfHops) {
            throw new IllegalArgumentException(
                    "TemporalShortestPathVertexProgram optimizes temporal timestamps and does not support custom distance traversals; use maxDistance to limit hop count");
        }
        this.includeEdges = configuration.getBoolean(INCLUDE_EDGES, false);

        if (configuration.containsKey(TARGET))
            this.target = TemporalPathTarget.valueOf(configuration.getString(TARGET));
        if (!configuration.containsKey(EDGE_TRAVERSAL))
            this.edgeTraversal = new PureTraversal<>(defaultEdgeTraversalFor(this.target));
        this.initialTime = configuration.containsKey(INITIAL_TIME)
                ? Lifetime.toTemporalMillis(configuration.getProperty(INITIAL_TIME))
                : defaultInitialTimeFor(this.target);

        this.standalone = !configuration.containsKey(VertexProgramStep.ROOT_TRAVERSAL);

        if (!this.standalone) {
            this.traversal = PureTraversal.loadState(configuration, VertexProgramStep.ROOT_TRAVERSAL, graph);
            final String programStepId = configuration.getString(ProgramVertexProgramStep.STEP_ID);
            for (final Step step : this.traversal.get().getSteps()) {
                if (step.getId().equals(programStepId)) {
                    //noinspection unchecked
                    this.programStep = step;
                    break;
                }
            }
        }

        // restore halted traversers from the configuration and build an index for direct access
        this.haltedTraversers = TraversalVertexProgram.loadHaltedTraversers(configuration);
        this.haltedTraversersIndex = new IndexedTraverserSet<>(v -> v);
        for (final Traverser.Admin<Vertex> traverser : this.haltedTraversers) {
            this.haltedTraversersIndex.add(traverser.split());
        }
        this.memoryComputeKeys.add(MemoryComputeKey.of(TEMPORAL_PATHS, Operator.addAll, true, !standalone));
    }

    @Override
    public void storeState(final Configuration configuration) {
        VertexProgram.super.storeState(configuration);
        this.sourceVertexFilterTraversal.storeState(configuration, SOURCE_VERTEX_FILTER);
        this.targetVertexFilterTraversal.storeState(configuration, TARGET_VERTEX_FILTER);
        this.edgeTraversal.storeState(configuration, EDGE_TRAVERSAL);
        this.distanceTraversal.storeState(configuration, DISTANCE_TRAVERSAL);
        configuration.setProperty(INCLUDE_EDGES, this.includeEdges);

        configuration.setProperty(TARGET, this.target.name());
        configuration.setProperty(INITIAL_TIME, this.initialTime);

        if (this.maxDistance != null)
            configuration.setProperty(MAX_DISTANCE, maxDistance);
        if (this.traversal != null) {
            this.traversal.storeState(configuration, ProgramVertexProgramStep.ROOT_TRAVERSAL);
            configuration.setProperty(ProgramVertexProgramStep.STEP_ID, this.programStep.getId());
        }
        TraversalVertexProgram.storeHaltedTraversers(configuration, this.haltedTraversers);
    }

    @Override
    public Set<VertexComputeKey> getVertexComputeKeys() {
        return VERTEX_COMPUTE_KEYS;
    }

    @Override
    public Set<MemoryComputeKey> getMemoryComputeKeys() {
        return memoryComputeKeys;
    }

    @Override
    public Set<MessageScope> getMessageScopes(final Memory memory) {
        return Collections.emptySet();
    }

    @Override
    public VertexProgram<Triplet<Path, Edge, Pair<Long, Long>>> clone() {
        try {
            final TemporalShortestPathVertexProgram clone = (TemporalShortestPathVertexProgram) super.clone();
            if (null != this.edgeTraversal)
                clone.edgeTraversal = this.edgeTraversal.clone();
            if (null != this.sourceVertexFilterTraversal)
                clone.sourceVertexFilterTraversal = this.sourceVertexFilterTraversal.clone();
            if (null != this.targetVertexFilterTraversal)
                clone.targetVertexFilterTraversal = this.targetVertexFilterTraversal.clone();
            if (null != this.distanceTraversal)
                clone.distanceTraversal = this.distanceTraversal.clone();
            if (null != this.traversal) {
                clone.traversal = this.traversal.clone();
                for (final Step step : clone.traversal.get().getSteps()) {
                    if (step.getId().equals(this.programStep.getId())) {
                        //noinspection unchecked
                        clone.programStep = step;
                        break;
                    }
                }
            }
            return clone;
        } catch (final CloneNotSupportedException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    @Override
    public GraphComputer.ResultGraph getPreferredResultGraph() {
        return GraphComputer.ResultGraph.ORIGINAL;
    }

    @Override
    public GraphComputer.Persist getPreferredPersist() {
        return GraphComputer.Persist.NOTHING;
    }

    @Override
    public void setup(final Memory memory) {
        memory.set(VOTE_TO_HALT, true);
        memory.set(STATE, EXCHANGE_LIFETIMES);
    }

    @Override
    public void execute(final Vertex vertex, final Messenger<Triplet<Path, Edge, Pair<Long, Long>>> messenger, final Memory memory) {

        final int state = memory.<Integer>get(STATE);
        switch (state) {

            case EXCHANGE_LIFETIMES:
                // Copy halted traversers from memory to the respective vertices so later supersteps can
                // always expect the HALTED_TRAVERSERS property to be available.
                copyHaltedTraversersFromMemory(vertex);
                broadcastVertexLifetime(vertex, messenger);
                return;

            case COLLECT_PATHS:
                collectShortestPaths(vertex, memory);
                return;

            case UPDATE_HALTED_TRAVERSERS:
                updateHaltedTraversers(vertex, memory);
                return;
        }

        boolean voteToHalt = true;

        if (state == INIT_SEARCH) {

            storeNeighborLifetimes(vertex, messenger);

            // ignore vertices that don't pass the start-vertex filter
            if (!isStartVertex(vertex)) {
                memory.add(VOTE_TO_HALT, true);
                return;
            }

            // start to track paths for all valid start-vertices
            final Map<Vertex, Pair<Number, Set<Path>>> paths = new HashMap<>();
            final Map<Vertex, Pair<Number, Set<Path>>> causalTimes = new HashMap<>();
            final Path path;
            final Set<Path> pathSet = new HashSet<>();
            final Set<Path> causalPathSet = new HashSet<>();

            pathSet.add(path = makePath(vertex));
            causalPathSet.add(path);
            final Vertex detachedVertex = path.get(0);
            paths.put(detachedVertex, Pair.with(this.initialTime, pathSet));
            causalTimes.put(detachedVertex, Pair.with(this.initialTime, causalPathSet));

            vertex.property(VertexProperty.Cardinality.single, PATHS, paths);
            vertex.property(VertexProperty.Cardinality.single, CAUSAL_TIMES, causalTimes);

            // send messages to valid adjacent vertices
            if (this.maxDistance == null || NumberHelper.compare(0, this.maxDistance) < 0) {
                processEdges(vertex, path, this.initialTime, messenger);
            }

            voteToHalt = false;

        } else {

            // load existing paths to this vertex and extend them based on messages received from adjacent vertices
            final Map<Vertex, Pair<Number, Set<Path>>> paths =
                    vertex.<Map<Vertex, Pair<Number, Set<Path>>>>property(PATHS).orElseGet(HashMap::new);
            final Map<Vertex, Pair<Number, Set<Path>>> causalTimes =
                    vertex.<Map<Vertex, Pair<Number, Set<Path>>>>property(CAUSAL_TIMES).orElseGet(HashMap::new);
            final Iterator<Triplet<Path, Edge, Pair<Long, Long>>> iterator = messenger.receiveMessages();

            // Defer edge propagation until all messages in this superstep have been relaxed so that
            // message arrival order across parallel workers cannot cause dominated paths to be broadcast.
            boolean anyPathsUpdated = false;
            Map<Vertex, Pair<Number, Set<Path>>> pendingPropagations = null;

            while (iterator.hasNext()) {

                final Triplet<Path, Edge, Pair<Long, Long>> triplet = iterator.next();
                final Path sourcePath = triplet.getValue0();
                final Edge edge = triplet.getValue1();
                final Pair<Long, Long> times = triplet.getValue2();
                final Number distance = times.getValue0();
                final Number nextCausalTime = times.getValue1();
                final Vertex sourceVertex = sourcePath.get(0);

                Path candidatePath = null;

                // already know a path coming from this source vertex?
                if (paths.containsKey(sourceVertex)) {

                    final Number currentShortestDistance = paths.get(sourceVertex).getValue0();
                    final int cmp = NumberHelper.compare(distance, currentShortestDistance);

                    final boolean isBetter;
                    final boolean isEqual = (cmp == 0);
                    if (this.target == TemporalPathTarget.EARLIEST_ARRIVAL || this.target == TemporalPathTarget.EARLIEST_DEPARTURE) {
                        isBetter = (cmp < 0);
                    } else {
                        isBetter = (cmp > 0);
                    }

                    if (isBetter || isEqual) {
                        candidatePath = extendPath(sourcePath, this.includeEdges ? edge : null, vertex);
                        if (!exceedsMaxDistance(candidatePath, distance)) {
                            if (isBetter) {
                                // if the path length is smaller than the current shortest path's length, replace the
                                // current set of shortest paths
                                final Set<Path> pathSet = new HashSet<>();
                                pathSet.add(candidatePath);
                                paths.put(sourceVertex, Pair.with(distance, pathSet));
                                anyPathsUpdated = true;
                            } else if (paths.get(sourceVertex).getValue1().add(candidatePath)) {
                                // if the path length is equal to the current shortest path's length, add the new path
                                // to the set of shortest paths
                                anyPathsUpdated = true;
                            }
                        }
                    }
                } else {
                    candidatePath = extendPath(sourcePath, this.includeEdges ? edge : null, vertex);
                    if (!exceedsMaxDistance(candidatePath, distance)) {
                        // store the new path as the shortest path from the source vertex to the current vertex
                        final Set<Path> pathSet = new HashSet<>();
                        pathSet.add(candidatePath);
                        paths.put(sourceVertex, Pair.with(distance, pathSet));
                        anyPathsUpdated = true;
                    }
                }

                // Track the best causal time and the set of paths achieving that best causal time at this vertex
                // per sourceVertex so that intermediate paths with an optimal (or tied-optimal) causal arrival/departure
                // time deterministically unlock downstream edges.
                final Pair<Number, Set<Path>> currentBestCausalPair = causalTimes.get(sourceVertex);
                final boolean isBetterCausal;
                final boolean isEqualCausal;
                if (currentBestCausalPair == null) {
                    isBetterCausal = true;
                    isEqualCausal = false;
                } else {
                    final int causalCmp = NumberHelper.compare(nextCausalTime, currentBestCausalPair.getValue0());
                    isEqualCausal = (causalCmp == 0);
                    if (this.target == TemporalPathTarget.EARLIEST_ARRIVAL || this.target == TemporalPathTarget.EARLIEST_DEPARTURE) {
                        isBetterCausal = (causalCmp < 0);
                    } else {
                        isBetterCausal = (causalCmp > 0);
                    }
                }

                if (isBetterCausal || isEqualCausal) {
                    if (candidatePath == null) {
                        candidatePath = extendPath(sourcePath, this.includeEdges ? edge : null, vertex);
                    }
                    if (!exceedsMaxDistance(candidatePath, distance)) {
                        if (isBetterCausal) {
                            final Set<Path> causalPathSet = new HashSet<>();
                            causalPathSet.add(candidatePath);
                            causalTimes.put(sourceVertex, Pair.with(nextCausalTime, causalPathSet));
                            if (pendingPropagations == null) {
                                pendingPropagations = new HashMap<>();
                            }
                            final Set<Path> propSet = new HashSet<>();
                            propSet.add(candidatePath);
                            pendingPropagations.put(sourceVertex, Pair.with(nextCausalTime, propSet));
                        } else if (currentBestCausalPair.getValue1().add(candidatePath)) {
                            if (pendingPropagations == null) {
                                pendingPropagations = new HashMap<>();
                            }
                            pendingPropagations.computeIfAbsent(sourceVertex,
                                    k -> Pair.with(nextCausalTime, new HashSet<>())).getValue1().add(candidatePath);
                        }
                    }
                }
            }

            if (anyPathsUpdated || pendingPropagations != null) {
                vertex.property(VertexProperty.Cardinality.single, PATHS, paths);
            }
            if (pendingPropagations != null) {
                vertex.property(VertexProperty.Cardinality.single, CAUSAL_TIMES, causalTimes);
                for (final Pair<Number, Set<Path>> prop : pendingPropagations.values()) {
                    final Number bestCausalTime = prop.getValue0();
                    for (final Path propPath : prop.getValue1()) {
                        processEdges(vertex, propPath, bestCausalTime, messenger);
                    }
                }
                voteToHalt = false;
            }
        }

        // VOTE_TO_HALT will be set to true if an iteration hasn't found any new paths
        memory.add(VOTE_TO_HALT, voteToHalt);
    }

    @Override
    public boolean terminate(final Memory memory) {
        final int state = memory.get(STATE);
        if (state == EXCHANGE_LIFETIMES) {
            if (this.haltedTraversersIndex != null) {
                this.haltedTraversersIndex.clear();
            }
            memory.set(STATE, INIT_SEARCH);
            memory.set(VOTE_TO_HALT, true);
            return false;
        }
        final boolean voteToHalt = memory.get(VOTE_TO_HALT);
        if (state == INIT_SEARCH) {
            if (voteToHalt) {
                memory.set(STATE, COLLECT_PATHS);
            } else {
                memory.set(STATE, SEARCH);
                memory.set(VOTE_TO_HALT, true);
            }
            return false;
        }
        if (voteToHalt) {
            if (state == COLLECT_PATHS) {
                // After paths were collected,
                // a) the VP is done in standalone mode (paths will be in memory) or
                // b) the halted traversers will be updated in order to have the paths available in the traversal
                if (this.standalone) return true;
                memory.set(STATE, UPDATE_HALTED_TRAVERSERS);
                return false;
            }
            if (state == UPDATE_HALTED_TRAVERSERS) return true;
            else memory.set(STATE, COLLECT_PATHS); // collect paths if no new paths were found
            return false;
        } else {
            memory.set(VOTE_TO_HALT, true);
            return false;
        }
    }

    @Override
    public String toString() {

        final List<String> options = new ArrayList<>();
        final Function<String, String> shortName = name -> name.substring(name.lastIndexOf(".") + 1);

        if (!this.sourceVertexFilterTraversal.equals(DEFAULT_VERTEX_FILTER_TRAVERSAL)) {
            options.add(shortName.apply(SOURCE_VERTEX_FILTER) + "=" + this.sourceVertexFilterTraversal.get());
        }

        if (!this.targetVertexFilterTraversal.equals(DEFAULT_VERTEX_FILTER_TRAVERSAL)) {
            options.add(shortName.apply(TARGET_VERTEX_FILTER) + "=" + this.targetVertexFilterTraversal.get());
        }

        if (!this.edgeTraversal.equals(DEFAULT_EDGE_TRAVERSAL)) {
            options.add(shortName.apply(EDGE_TRAVERSAL) + "=" + this.edgeTraversal.get());
        }

        if (!this.distanceTraversal.equals(DEFAULT_DISTANCE_TRAVERSAL)) {
            options.add(shortName.apply(DISTANCE_TRAVERSAL) + "=" + this.distanceTraversal.get());
        }

        options.add(shortName.apply(TARGET) + "=" + this.target);
        options.add(shortName.apply(INITIAL_TIME) + "=" + this.initialTime);
        if (this.maxDistance != null) {
            options.add(shortName.apply(MAX_DISTANCE) + "=" + this.maxDistance);
        }
        options.add(shortName.apply(INCLUDE_EDGES) + "=" + this.includeEdges);

        return StringFactory.vertexProgramString(this, String.join(", ", options));
    }

    //////////////////////////////

    private void copyHaltedTraversersFromMemory(final Vertex vertex) {
        final Collection<Traverser.Admin<Vertex>> traversers = this.haltedTraversersIndex.get(vertex);
        if (traversers != null) {
            final TraverserSet<Vertex> newHaltedTraversers = new TraverserSet<>();
            newHaltedTraversers.addAll(traversers);
            vertex.property(VertexProperty.Cardinality.single, TraversalVertexProgram.HALTED_TRAVERSERS, newHaltedTraversers);
        }
    }


    private static Path makePath(final Vertex newVertex) {
        return extendPath(null, newVertex);
    }

    private static Path extendPath(final Path currentPath, final Element... elements) {
        Path result = ImmutablePath.make();
        if (currentPath != null) {
            for (final Object o : currentPath.objects()) {
                result = result.extend(o, Collections.emptySet());
            }
        }
        for (final Element element : elements) {
            if (element != null) {
                result = result.extend(ReferenceFactory.detach(element), Collections.emptySet());
            }
        }
        return result;
    }

    private boolean isStartVertex(final Vertex vertex) {
        // use the sourceVertexFilterTraversal if the VP is running in standalone mode (not part of a traversal)
        if (this.standalone) {
            final Traversal.Admin<Vertex, ?> filterTraversal = this.sourceVertexFilterTraversal.getPure();
            filterTraversal.addStart(filterTraversal.getTraverserGenerator().generate(vertex, filterTraversal.getStartStep(), 1));
            return filterTraversal.hasNext();
        }
        // ...otherwise use halted traversers to determine whether this is a start vertex
        return vertex.property(TraversalVertexProgram.HALTED_TRAVERSERS).isPresent();
    }

    private boolean isEndVertex(final Vertex vertex) {
        final Traversal.Admin<Vertex, ?> filterTraversal = this.targetVertexFilterTraversal.getPure();
        //noinspection unchecked
        final Step<Vertex, Vertex> startStep = (Step<Vertex, Vertex>) filterTraversal.getStartStep();
        filterTraversal.addStart(filterTraversal.getTraverserGenerator().generate(vertex, startStep, 1));
        return filterTraversal.hasNext();
    }

    private void broadcastVertexLifetime(final Vertex vertex,
                                         final Messenger<Triplet<Path, Edge, Pair<Long, Long>>> messenger) {
        if (!Lifetime.hasLifetimeProperties(vertex)) {
            return;
        }
        final Lifetime vLt = Lifetime.getLifetimeFromProperties(vertex);
        if (vLt.isUnbounded()) {
            return;
        }
        final Map<Object, Vertex> neighbors = new HashMap<>();
        final Iterator<Edge> edges = vertex.edges(Direction.BOTH);
        try {
            while (edges.hasNext()) {
                final Edge edge = edges.next();
                Vertex otherV = edge.inVertex();
                if (otherV.equals(vertex)) {
                    otherV = edge.outVertex();
                }
                if (!otherV.equals(vertex)) {
                    neighbors.putIfAbsent(otherV.id(), ReferenceFactory.detach(otherV));
                }
            }
        } finally {
            CloseableIterator.closeIterator(edges);
        }
        if (neighbors.isEmpty()) {
            return;
        }
        final Path selfPath = makePath(vertex);
        if (vLt.isEmpty()) {
            final Triplet<Path, Edge, Pair<Long, Long>> emptyMsg = Triplet.with(selfPath, null, Pair.with(1L, 0L));
            for (final Vertex neighbor : neighbors.values()) {
                messenger.sendMessage(MessageScope.Global.of(neighbor), emptyMsg);
            }
            return;
        }
        final int count = vLt.getIntervalCount();
        for (final Vertex neighbor : neighbors.values()) {
            final MessageScope.Global scope = MessageScope.Global.of(neighbor);
            for (int i = 0; i < count; i++) {
                messenger.sendMessage(scope,
                        Triplet.with(selfPath, null, Pair.with(vLt.getStartMillis(i), vLt.getEndMillis(i))));
            }
        }
    }

    private void storeNeighborLifetimes(final Vertex vertex,
                                        final Messenger<Triplet<Path, Edge, Pair<Long, Long>>> messenger) {
        final Iterator<Triplet<Path, Edge, Pair<Long, Long>>> messages = messenger.receiveMessages();
        if (!messages.hasNext()) {
            return;
        }
        final Map<Object, List<Lifetime.Interval>> collected = new HashMap<>();
        final Set<Object> emptyNeighbors = new HashSet<>();
        while (messages.hasNext()) {
            final Triplet<Path, Edge, Pair<Long, Long>> msg = messages.next();
            final Vertex sender = msg.getValue0().get(0);
            final Pair<Long, Long> bounds = msg.getValue2();
            final long s = bounds.getValue0();
            final long e = bounds.getValue1();
            if (s > e) {
                emptyNeighbors.add(sender.id());
            } else {
                collected.computeIfAbsent(sender.id(), k -> new ArrayList<>()).add(new Lifetime.Interval(s, e));
            }
        }
        final Map<Object, Lifetime> neighborLifetimes = new HashMap<>(collected.size() + emptyNeighbors.size());
        for (final Object emptyId : emptyNeighbors) {
            neighborLifetimes.put(emptyId, Lifetime.EMPTY);
        }
        for (final Map.Entry<Object, List<Lifetime.Interval>> entry : collected.entrySet()) {
            if (!emptyNeighbors.contains(entry.getKey())) {
                neighborLifetimes.put(entry.getKey(), Lifetime.from(entry.getValue()));
            }
        }
        if (!neighborLifetimes.isEmpty()) {
            vertex.property(VertexProperty.Cardinality.single, NEIGHBOR_LIFETIMES, neighborLifetimes);
        }
    }

    private void processEdges(final Vertex vertex, final Path currentPath, final Number currentDistance,
                              final Messenger<Triplet<Path, Edge, Pair<Long, Long>>> messenger) {

        final Map<Object, Lifetime> neighborLifetimes =
                vertex.<Map<Object, Lifetime>>property(NEIGHBOR_LIFETIMES).orElse(null);
        final Traversal.Admin<Vertex, Edge> edgeTraversal = this.edgeTraversal.getPure();
        edgeTraversal.addStart(edgeTraversal.getTraverserGenerator().generate(vertex, edgeTraversal.getStartStep(), 1));

        while (edgeTraversal.hasNext()) {
            final Edge edge = edgeTraversal.next();

            Vertex otherV = edge.inVertex();
            if (otherV.equals(vertex))
                otherV = edge.outVertex();

            if (currentPath.objects().contains(otherV)) continue;

            Lifetime lifetime = org.apache.tinkerpop.gremlin.util.LifetimeHelper.resolveEffectiveLifetime(edge);
            if (neighborLifetimes != null && !lifetime.isEmpty()) {
                final Lifetime neighborLt = neighborLifetimes.get(otherV.id());
                if (neighborLt != null) {
                    lifetime = lifetime.intersection(neighborLt);
                }
            }
            if (lifetime.isEmpty()) continue;

            long cTime = currentDistance.longValue();
            final boolean isForward = (this.target == TemporalPathTarget.EARLIEST_ARRIVAL || this.target == TemporalPathTarget.EARLIEST_DEPARTURE);
            final boolean isStatic = org.apache.tinkerpop.gremlin.util.LifetimeHelper.isStaticEdge(edge);
            final int optimalIdx;
            if (isStatic) {
                optimalIdx = isForward
                        ? org.apache.tinkerpop.gremlin.util.LifetimeHelper.findFirstInstantIntervalAtOrAfter(lifetime, cTime)
                        : org.apache.tinkerpop.gremlin.util.LifetimeHelper.findLastInstantIntervalAtOrBefore(lifetime, cTime);
            } else {
                optimalIdx = isForward
                        ? lifetime.getFirstIntervalIndexStartingAfter(cTime)
                        : lifetime.getLastIntervalIndexEndingBefore(cTime);
            }

            if (optimalIdx >= 0) {
                final long bestStart;
                final long bestEnd;
                if (isStatic) {
                    final long instant;
                    if (isForward) {
                        instant = Math.max(cTime, lifetime.getStartMillis(optimalIdx));
                    } else {
                        final long maxInst = org.apache.tinkerpop.gremlin.util.LifetimeHelper.intervalMaxInstant(
                                lifetime.getStartMillis(optimalIdx), lifetime.getEndMillis(optimalIdx));
                        instant = Math.min(cTime, maxInst);
                    }
                    bestStart = instant;
                    bestEnd = instant;
                } else {
                    bestStart = lifetime.getStartMillis(optimalIdx);
                    bestEnd = lifetime.getEndMillis(optimalIdx);
                }
                final long passTime;
                final long nextCausalTime;
                if (this.target == TemporalPathTarget.EARLIEST_ARRIVAL) {
                    passTime = bestEnd;
                    nextCausalTime = bestEnd;
                } else if (this.target == TemporalPathTarget.EARLIEST_DEPARTURE) {
                    passTime = bestStart;
                    nextCausalTime = bestEnd;
                } else if (this.target == TemporalPathTarget.LATEST_DEPARTURE) {
                    passTime = bestStart;
                    nextCausalTime = bestStart;
                } else {
                    passTime = bestEnd;
                    nextCausalTime = bestStart;
                }

                messenger.sendMessage(MessageScope.Global.of(ReferenceFactory.detach(otherV)),
                        Triplet.with(currentPath, this.includeEdges ? ReferenceFactory.detach(edge) : null,
                                Pair.with(passTime, nextCausalTime)));
            }
        }
    }

    private void updateHaltedTraversers(final Vertex vertex, final Memory memory) {
        if (isStartVertex(vertex)) {
            final List<Path> paths = memory.exists(TEMPORAL_PATHS) ? memory.get(TEMPORAL_PATHS) : Collections.emptyList();
            if (vertex.property(TraversalVertexProgram.HALTED_TRAVERSERS).isPresent()) {
                // replace the current set of halted traversers with new new traversers that hold the shortest paths
                // found for this vertex
                final TraverserSet<Vertex> haltedTraversers = vertex.value(TraversalVertexProgram.HALTED_TRAVERSERS);
                final TraverserSet<Path> newHaltedTraversers = new TraverserSet<>();
                for (final Traverser.Admin<Vertex> traverser : haltedTraversers) {
                    final Vertex v = traverser.get();
                    for (final Path path : paths) {
                        if (path.get(0).equals(v)) {
                            newHaltedTraversers.add(traverser.split(path, this.programStep));
                        }
                    }
                }
                vertex.property(VertexProperty.Cardinality.single, TraversalVertexProgram.HALTED_TRAVERSERS, newHaltedTraversers);
            }
        }
    }

    private boolean exceedsMaxDistance(final Path path, final Number distance) {
        if (this.maxDistance == null) return false;
        final int hops = this.includeEdges ? (path.size() - 1) / 2 : path.size() - 1;
        return NumberHelper.compare(hops, this.maxDistance) > 0;
    }

    /**
     * Move any valid path into the VP's memory.
     * @param vertex The current vertex.
     * @param memory The VertexProgram's memory.
     */
    private void collectShortestPaths(final Vertex vertex, final Memory memory) {

        final VertexProperty<Map<Vertex, Pair<Number, Set<Path>>>> causalProperty = vertex.property(CAUSAL_TIMES);
        if (causalProperty.isPresent()) {
            causalProperty.remove();
        }

        final VertexProperty<Map<Vertex, Pair<Number, Set<Path>>>> pathProperty = vertex.property(PATHS);

        if (pathProperty.isPresent()) {

            final Map<Vertex, Pair<Number, Set<Path>>> paths = pathProperty.value();
            pathProperty.remove();

            final List<Path> result = new ArrayList<>();

            if (isEndVertex(vertex)) {
                for (final Pair<Number, Set<Path>> pair : paths.values()) {
                    for (final Path path : pair.getValue1()) {
                        if (!exceedsMaxDistance(path, pair.getValue0())) {
                            result.add(path);
                        }
                    }
                }
            }

            memory.add(TEMPORAL_PATHS, result);
        }
    }

    //////////////////////////////

    public static Builder build() {
        return new Builder();
    }

    @SuppressWarnings("WeakerAccess")
    public static final class Builder extends AbstractVertexProgramBuilder<Builder> {


        private Builder() {
            super(TemporalShortestPathVertexProgram.class);
        }

        
        public Builder target(final TemporalPathTarget target) {
            if (null == target) throw Graph.Exceptions.argumentCanNotBeNull("target");
            this.configuration.setProperty(TARGET, target.name());
            return this;
        }

        public Builder initialTime(final long initialTime) {
            this.configuration.setProperty(INITIAL_TIME, initialTime);
            return this;
        }

        public Builder source(final Traversal<Vertex, ?> sourceVertexFilter) {
            if (null == sourceVertexFilter) throw Graph.Exceptions.argumentCanNotBeNull("sourceVertexFilter");
            PureTraversal.storeState(this.configuration, SOURCE_VERTEX_FILTER, sourceVertexFilter.asAdmin());
            return this;
        }

        public Builder target(final Traversal<Vertex, ?> targetVertexFilter) {
            if (null == targetVertexFilter) throw Graph.Exceptions.argumentCanNotBeNull("targetVertexFilter");
            PureTraversal.storeState(this.configuration, TARGET_VERTEX_FILTER, targetVertexFilter.asAdmin());
            return this;
        }

        public Builder edgeDirection(final Direction direction) {
            if (null == direction) throw Graph.Exceptions.argumentCanNotBeNull("direction");
            return edgeTraversal(__.toE(direction));
        }

        public Builder edgeTraversal(final Traversal<Vertex, Edge> edgeTraversal) {
            if (null == edgeTraversal) throw Graph.Exceptions.argumentCanNotBeNull("edgeTraversal");
            PureTraversal.storeState(this.configuration, EDGE_TRAVERSAL, edgeTraversal.asAdmin());
            return this;
        }

        public Builder distanceProperty(final String distance) {
            //noinspection unchecked
            return distance != null
                    ? distanceTraversal(__.values(distance)) // todo: (Traversal) new ElementValueTraversal<>(distance)
                    : distanceTraversal(DEFAULT_DISTANCE_TRAVERSAL.getPure());
        }

        public Builder distanceTraversal(final Traversal<Edge, Number> distanceTraversal) {
            if (null == distanceTraversal) throw Graph.Exceptions.argumentCanNotBeNull("distanceTraversal");
            PureTraversal.storeState(this.configuration, DISTANCE_TRAVERSAL, distanceTraversal.asAdmin());
            return this;
        }

        public Builder maxDistance(final Number distance) {
            if (null != distance)
                this.configuration.setProperty(MAX_DISTANCE, distance);
            else
                this.configuration.clearProperty(MAX_DISTANCE);
            return this;
        }

        public Builder includeEdges(final boolean include) {
            this.configuration.setProperty(INCLUDE_EDGES, include);
            return this;
        }
    }

    ////////////////////////////

    @Override
    public Features getFeatures() {
        return new Features() {
            @Override
            public boolean requiresGlobalMessageScopes() {
                return true;
            }

            @Override
            public boolean requiresVertexPropertyAddition() {
                return true;
            }
        };
    }
}