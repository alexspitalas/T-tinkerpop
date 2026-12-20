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

import org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.TemporalPageRankVertexProgramStep;
import org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.TemporalShortestPathVertexProgramStep;
import org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.TraversalVertexProgramStep;
import org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.VertexProgramStep;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.BranchStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.LocalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.OptionalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.RepeatStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.UnionStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.AtTimeStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.FilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.WindowStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.CoalesceStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.CountGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.EdgeOtherVertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.EdgeVertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.NoOpBarrierStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.FlatMapStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.PropertiesStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.PropertyValueStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.traverser.TraverserRequirement;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalHelper;
import org.apache.tinkerpop.gremlin.process.computer.Computer;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.structure.Direction;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.PropertyType;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;
import org.apache.tinkerpop.gremlin.structure.temporal.TemporalElement;
import org.apache.tinkerpop.gremlin.structure.util.StringFactory;
import org.apache.tinkerpop.gremlin.util.LifetimeHelper;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A minimal compile-time strategy that handles the OLAP case for {@code atTime} and {@code window}.
 *
 * <p>Regular OLTP traversals need no strategy: {@link AtTimeStep} and {@link WindowStep} wrap passing elements in
 * {@link org.apache.tinkerpop.gremlin.structure.temporal.TemporalVertex} /
 * {@link org.apache.tinkerpop.gremlin.structure.temporal.TemporalEdge} decorators and the
 * temporal filter propagates automatically through graph navigation.</p>
 *
 * <p>OLAP algorithms ({@code pageRank()}, {@code shortestPath()}, etc.) operate natively on 
 * the underlying storage via a {@link org.apache.tinkerpop.gremlin.process.computer.GraphComputer}. 
 * Because GraphComputers bypass read-only wrapper graphs, this strategy configures the 
 * {@link VertexProgramStep}'s {@link Computer} with standard {@code GraphFilter}s 
 * (using {@code vertices()} and {@code edges()}) to enforce 
 * the temporal bounds at the distributed execution layer.</p>
 *
 * <p>The strategy is a no-op when no {@link AtTimeStep}, {@link WindowStep} or no {@link VertexProgramStep}
 * is present, so it is safe to register globally.</p>
 *
 * @author Alex Spitalas
 */
public final class TemporalGraphViewStrategy
        extends AbstractTraversalStrategy<TraversalStrategy.OptimizationStrategy>
        implements TraversalStrategy.OptimizationStrategy {

    private static final TemporalGraphViewStrategy INSTANCE = new TemporalGraphViewStrategy();
    private static final Set<Class<? extends OptimizationStrategy>> PRIORS = new HashSet<>(Arrays.asList(
            IncidentToAdjacentStrategy.class,
            AdjacentToIncidentStrategy.class,
            InlineFilterStrategy.class,
            FilterRankingStrategy.class,
            RepeatUnrollStrategy.class
    ));

    private TemporalGraphViewStrategy() {}

    private Object readResolve() {
        return INSTANCE;
    }

    @Override
    public Set<Class<? extends OptimizationStrategy>> applyPrior() {
        return PRIORS;
    }

    @Override
    public void apply(final Traversal.Admin<?, ?> traversal) {
        final boolean isComputerTraversal = traversal.getParent() instanceof VertexProgramStep;
        if (!traversal.isRoot() && !isComputerTraversal) return;

        final boolean hasTemporalViewStep =
                TraversalHelper.hasStepOfAssignableClassRecursively(AtTimeStep.class, traversal) ||
                TraversalHelper.hasStepOfAssignableClassRecursively(WindowStep.class, traversal);

        if (isComputerTraversal) {
            if (hasTemporalViewStep) {
                rewriteVertexMoves(traversal, WindowState.UNWINDOWED);
            }
            return;
        }

        // Fast-path: no OLAP step.
        // For external storage providers (e.g., JanusGraph) whose ProviderOptimizationStrategy replaces
        // VertexStep/PropertiesStep with storage-native steps that unwrap WrappedVertex and bypass
        // TemporalVertex/TemporalEdge decorators, rewrite windowed OLTP navigation explicitly (analogous
        // to TinkerPop's SubgraphStrategy) so temporal view semantics remain 100% storage-agnostic.
        if (!TraversalHelper.hasStepOfAssignableClass(VertexProgramStep.class, traversal)) {
            if (hasTemporalViewStep && hasExternalProviderOptimizationStrategy(traversal)) {
                final boolean preserveExactPathSteps = requiresFullPath(traversal);
                rewriteProviderOltpTraversal(traversal, OltpScopeState.UNWINDOWED, preserveExactPathSteps);
            }
            return;
        }

        if (hasTemporalViewStep) {
            rewriteVertexMoves(traversal, WindowState.UNWINDOWED);
        }

        // Track active temporal bounds in traversal order across top-level steps and TraversalVertexProgramStep children,
        // and configure subsequent non-traversal VertexProgramSteps (e.g. PageRank, ShortestPath, TemporalShortestPath).
        WindowState state = WindowState.UNWINDOWED;

        for (final Step<?, ?> step : traversal.getSteps()) {
            if (step instanceof GraphStep && !((GraphStep<?, ?>) step).isStartStep()) {
                state = WindowState.UNWINDOWED;
            } else if (step instanceof WindowStep) {
                state = state.withWindow(((WindowStep<?>) step).getWindow());
            } else if (step instanceof AtTimeStep) {
                state = state.withAtTime(((AtTimeStep<?>) step).getInstant());
            } else if (isBranchOrLoopStep(step)) {
                state = advanceBranchState((TraversalParent) step, state);
            } else if (step instanceof TraversalVertexProgramStep) {
                final TraversalVertexProgramStep tvpStep = (TraversalVertexProgramStep) step;
                final WindowState inherited = state;
                final boolean hasMidGraphStep = hasMidTraversalGraphStep(tvpStep);
                for (final Traversal.Admin<?, ?> child : tvpStep.getGlobalChildren()) {
                    state = advanceWindowState(child, state);
                }
                if (inherited.heterogeneous) {
                    for (final Traversal.Admin<?, ?> child : tvpStep.getGlobalChildren()) {
                        rewriteVertexMoves(child, inherited);
                    }
                } else if (inherited.activeWindow != null) {
                    if (!hasMidGraphStep) {
                        tvpStep.setComputer(applyTemporalFilterToComputer(
                                tvpStep.getComputer(), inherited.activeWindow, inherited.singleAtTimeInstant));
                    }
                    for (final Traversal.Admin<?, ?> child : tvpStep.getGlobalChildren()) {
                        rewriteVertexMoves(child, inherited);
                    }
                }
            } else if (step instanceof VertexProgramStep) {
                final VertexProgramStep vpStep = (VertexProgramStep) step;
                if (vpStep.isPrecededByMidTraversalGraphStep()) {
                    state = WindowState.UNWINDOWED;
                }
                if (state.heterogeneous) {
                    throw heterogeneousOlapException(vpStep);
                }
                if (state.activeWindow != null) {
                    vpStep.setComputer(applyTemporalFilterToComputer(
                            vpStep.getComputer(), state.activeWindow, state.singleAtTimeInstant));
                    if (vpStep instanceof TemporalShortestPathVertexProgramStep) {
                        ((TemporalShortestPathVertexProgramStep) vpStep).setActiveWindow(state.activeWindow);
                    } else if (vpStep instanceof TemporalPageRankVertexProgramStep) {
                        ((TemporalPageRankVertexProgramStep) vpStep).setActiveWindow(state.activeWindow);
                    }
                }
            }
        }
    }

    private static UnsupportedOperationException heterogeneousOlapException(final Step<?, ?> step) {
        return new UnsupportedOperationException(
                "Heterogeneous post-branch temporal scopes cannot feed shared OLAP step '" +
                        step.getClass().getSimpleName() + "' under GraphComputer because StarGraph partitioning " +
                        "strips per-traverser decorators. Move downstream navigation or algorithm steps inside " +
                        "each branch to preserve exact per-branch temporal semantics.");
    }

    private static boolean isBranchOrLoopStep(final Step<?, ?> step) {
        return step instanceof UnionStep || step instanceof CoalesceStep
                || step instanceof OptionalStep || step instanceof BranchStep
                || step instanceof RepeatStep;
    }

    private static final class WindowState {
        static final WindowState UNWINDOWED = new WindowState(null, 0, null, false);
        static final WindowState HETEROGENEOUS = new WindowState(null, 0, null, true);

        final Lifetime activeWindow;
        final int temporalStepCount;
        final Date singleAtTimeInstant;
        final boolean heterogeneous;

        WindowState(final Lifetime activeWindow, final int temporalStepCount,
                    final Date singleAtTimeInstant, final boolean heterogeneous) {
            this.activeWindow = activeWindow;
            this.temporalStepCount = temporalStepCount;
            this.singleAtTimeInstant = singleAtTimeInstant;
            this.heterogeneous = heterogeneous;
        }

        WindowState withWindow(final Lifetime w) {
            if (this.heterogeneous) {
                return HETEROGENEOUS;
            }
            final Lifetime next = this.activeWindow == null ? w : this.activeWindow.intersection(w);
            return new WindowState(next, this.temporalStepCount + 1, null, false);
        }

        WindowState withAtTime(final Date inst) {
            if (this.heterogeneous) {
                return HETEROGENEOUS;
            }
            final Lifetime pt = Lifetime.from(inst, inst);
            final Lifetime next = this.activeWindow == null ? pt : this.activeWindow.intersection(pt);
            final int nextCount = this.temporalStepCount + 1;
            return new WindowState(next, nextCount, nextCount == 1 ? inst : null, false);
        }

        boolean sameScopeAs(final WindowState other) {
            return !this.heterogeneous && !other.heterogeneous
                    && Objects.equals(this.activeWindow, other.activeWindow);
        }
    }

    private static WindowState advanceWindowState(final Traversal.Admin<?, ?> traversal, final WindowState initial) {
        WindowState state = initial;
        for (final Step<?, ?> step : traversal.getSteps()) {
            if (step instanceof GraphStep && !((GraphStep<?, ?>) step).isStartStep()) {
                state = WindowState.UNWINDOWED;
            } else if (step instanceof WindowStep) {
                state = state.withWindow(((WindowStep<?>) step).getWindow());
            } else if (step instanceof AtTimeStep) {
                state = state.withAtTime(((AtTimeStep<?>) step).getInstant());
            } else if (isBranchOrLoopStep(step)) {
                state = advanceBranchState((TraversalParent) step, state);
            }
        }
        return state;
    }

    private static WindowState advanceBranchState(final TraversalParent parent, final WindowState incoming) {
        if (incoming.heterogeneous) {
            return WindowState.HETEROGENEOUS;
        }
        final List<Traversal.Admin<Object, Object>> branches = !parent.getGlobalChildren().isEmpty()
                ? parent.getGlobalChildren()
                : parent.getLocalChildren();
        if (branches.isEmpty()) {
            return incoming;
        }
        if (parent instanceof OptionalStep || parent instanceof RepeatStep) {
            for (final Traversal.Admin<?, ?> branch : branches) {
                final WindowState branchOut = advanceWindowState(branch, incoming);
                if (!branchOut.sameScopeAs(incoming)) {
                    return WindowState.HETEROGENEOUS;
                }
            }
            return incoming;
        }
        WindowState merged = null;
        for (final Traversal.Admin<?, ?> branch : branches) {
            final WindowState branchOut = advanceWindowState(branch, incoming);
            if (branchOut.heterogeneous) {
                return WindowState.HETEROGENEOUS;
            }
            if (merged == null) {
                merged = branchOut;
            } else if (!merged.sameScopeAs(branchOut)) {
                return WindowState.HETEROGENEOUS;
            } else {
                final Date sharedAt = (merged.singleAtTimeInstant != null
                        && merged.singleAtTimeInstant.equals(branchOut.singleAtTimeInstant))
                        ? merged.singleAtTimeInstant : null;
                merged = new WindowState(merged.activeWindow,
                        Math.max(merged.temporalStepCount, branchOut.temporalStepCount), sharedAt, false);
            }
        }
        return merged == null ? incoming : merged;
    }

    private static boolean hasMidTraversalGraphStep(final TraversalVertexProgramStep tvpStep) {
        for (final Traversal.Admin<?, ?> child : tvpStep.getGlobalChildren()) {
            for (final GraphStep gs : TraversalHelper.getStepsOfAssignableClassRecursively(GraphStep.class, child)) {
                if (!gs.isStartStep()) {
                    return true;
                }
            }
        }
        return false;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Computer applyTemporalFilterToComputer(final Computer computer,
                                                          final Lifetime activeWindow,
                                                          final Date singleAtTimeInstant) {
        final Traversal<Vertex, Vertex> vertexFilter;
        if (computer.getVertices() != null) {
            final Traversal.Admin<Vertex, Vertex> cloned = computer.getVertices().asAdmin().clone();
            if (singleAtTimeInstant != null) {
                cloned.addStep(new AtTimeStep<>(cloned, singleAtTimeInstant));
            } else {
                cloned.addStep(new WindowStep<>(cloned, activeWindow));
            }
            vertexFilter = cloned;
        } else {
            vertexFilter = singleAtTimeInstant != null ? __.atTime(singleAtTimeInstant) : __.window(activeWindow);
        }

        final Traversal<Vertex, Edge> edgeFilter;
        if (computer.getEdges() != null) {
            final Traversal.Admin<Vertex, Edge> cloned = computer.getEdges().asAdmin().clone();
            if (singleAtTimeInstant != null) {
                cloned.addStep(new AtTimeStep<>(cloned, singleAtTimeInstant));
            } else {
                cloned.addStep(new WindowStep<>(cloned, activeWindow));
            }
            edgeFilter = cloned;
        } else {
            edgeFilter = singleAtTimeInstant != null
                    ? (Traversal) __.bothE().atTime(singleAtTimeInstant)
                    : (Traversal) __.bothE().window(activeWindow);
        }

        return computer.vertices(vertexFilter).edges(edgeFilter);
    }

    public static TemporalGraphViewStrategy instance() {
        return INSTANCE;
    }

    private void rewriteVertexMoves(final Traversal.Admin<?, ?> traversal, final WindowState inheritedState) {
        WindowState currentState = inheritedState;
        final List<Step> originalSteps = new ArrayList<>(traversal.getSteps());
        if (!currentState.heterogeneous && currentState.activeWindow != null
                && !originalSteps.isEmpty() && originalSteps.get(0) instanceof GraphStep
                && ((GraphStep<?, ?>) originalSteps.get(0)).isStartStep()) {
            rewriteVertexMove(traversal, (Step<?, Vertex>) originalSteps.get(0), currentState.activeWindow);
        }

        for (final Step<?, ?> step : originalSteps) {
            if (step instanceof GraphStep && !((GraphStep<?, ?>) step).isStartStep()) {
                currentState = WindowState.UNWINDOWED;
            } else if (step instanceof WindowStep) {
                currentState = currentState.withWindow(((WindowStep<?>) step).getWindow());
            } else if (step instanceof AtTimeStep) {
                currentState = currentState.withAtTime(((AtTimeStep<?>) step).getInstant());
            } else if (step instanceof VertexStep || step instanceof EdgeVertexStep
                    || step instanceof EdgeOtherVertexStep || step instanceof PropertiesStep) {
                if (currentState.heterogeneous) {
                    throw heterogeneousOlapException(step);
                }
                if (currentState.activeWindow != null
                        && ((step instanceof VertexStep && ((VertexStep<?>) step).returnsVertex())
                        || step instanceof EdgeVertexStep || step instanceof EdgeOtherVertexStep)) {
                    rewriteVertexMove(traversal, (Step<?, Vertex>) step, currentState.activeWindow);
                }
            }

            if (step instanceof TraversalParent && !(step instanceof VertexProgramStep)) {
                final TraversalParent parent = (TraversalParent) step;
                final WindowState incomingState = currentState;
                // Only global children (e.g. repeat, union, choose, optional, coalesce) can cross
                // partitions on GraphComputer; injecting WindowStep after VertexStep inside a local
                // child violates ComputerVerificationStrategy's local star-graph constraint.
                for (final Traversal.Admin<?, ?> child : parent.getGlobalChildren()) {
                    rewriteVertexMoves(child, incomingState);
                }
                if (isBranchOrLoopStep(step)) {
                    currentState = advanceBranchState(parent, incomingState);
                }
            }
        }
    }

    private void rewriteVertexMove(final Traversal.Admin<?, ?> traversal, final Step<?, Vertex> step,
                                   final Lifetime bounds) {
        final Step<?, ?> nextStep = step.getNextStep();
        if (nextStep instanceof WindowStep && bounds.equals(((WindowStep<?>) nextStep).getWindow())) {
            return;
        }
        final WindowStep<Vertex> vertexWindowStep = new WindowStep<>(traversal, bounds);

        TraversalHelper.insertAfterStep(vertexWindowStep, step, traversal);
        TraversalHelper.copyLabels(step, vertexWindowStep, true);
    }

    private static boolean hasExternalProviderOptimizationStrategy(final Traversal.Admin<?, ?> traversal) {
        for (final TraversalStrategy<?> strategy : traversal.getStrategies().toList()) {
            if (strategy instanceof TraversalStrategy.ProviderOptimizationStrategy) {
                final String name = strategy.getClass().getName();
                if (!name.startsWith("org.apache.tinkerpop.gremlin.tinkergraph.")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final class OltpScopeState {
        static final OltpScopeState UNWINDOWED = new OltpScopeState(null, false);
        static final OltpScopeState DYNAMIC = new OltpScopeState(null, true);

        final Lifetime exactBounds;
        final boolean dynamicScope;

        private OltpScopeState(final Lifetime exactBounds, final boolean dynamicScope) {
            this.exactBounds = exactBounds;
            this.dynamicScope = dynamicScope;
        }

        boolean isScoped() {
            return this.exactBounds != null || this.dynamicScope;
        }

        OltpScopeState withBounds(final Lifetime bounds) {
            if (this.dynamicScope) {
                return DYNAMIC;
            }
            return new OltpScopeState(this.exactBounds == null ? bounds : this.exactBounds.intersection(bounds), false);
        }

        static OltpScopeState merge(final OltpScopeState a, final OltpScopeState b) {
            if (a.dynamicScope || b.dynamicScope) {
                return DYNAMIC;
            }
            if (Objects.equals(a.exactBounds, b.exactBounds)) {
                return a;
            }
            return DYNAMIC;
        }
    }

    private static boolean requiresFullPath(final Traversal.Admin<?, ?> traversal) {
        for (final Step<?, ?> step : traversal.getSteps()) {
            if (step.getRequirements().contains(TraverserRequirement.PATH)) {
                return true;
            }
            if (step instanceof TraversalParent) {
                final TraversalParent parent = (TraversalParent) step;
                for (final Traversal.Admin<?, ?> child : parent.getGlobalChildren()) {
                    if (requiresFullPath(child)) {
                        return true;
                    }
                }
                for (final Traversal.Admin<?, ?> child : parent.getLocalChildren()) {
                    if (requiresFullPath(child)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private OltpScopeState rewriteProviderOltpTraversal(final Traversal.Admin<?, ?> traversal,
                                                        final OltpScopeState inheritedState,
                                                        final boolean preserveExactPathSteps) {
        OltpScopeState state = inheritedState;
        final List<Step> originalSteps = new ArrayList<>(traversal.getSteps());

        for (final Step<?, ?> step : originalSteps) {
            if (step instanceof GraphStep && !((GraphStep<?, ?>) step).isStartStep()) {
                state = OltpScopeState.UNWINDOWED;
            } else if (step instanceof WindowStep) {
                state = state.withBounds(((WindowStep<?>) step).getWindow());
            } else if (step instanceof AtTimeStep) {
                final Date instant = ((AtTimeStep<?>) step).getInstant();
                state = state.withBounds(Lifetime.from(instant, instant));
            } else if (state.isScoped()) {
                if (step instanceof VertexStep) {
                    final VertexStep<?> vs = (VertexStep<?>) step;
                    Step<?, ?> leadingVertexStep = vs;
                    if (state.dynamicScope || (preserveExactPathSteps && vs.returnsVertex())) {
                        final Step scopedStep = new TemporalScopedVertexStep<>(traversal, vs.getReturnClass(), vs.getDirection(), vs.getEdgeLabels());
                        TraversalHelper.replaceStep((Step) vs, scopedStep, traversal);
                        TraversalHelper.copyLabels(vs, scopedStep, true);
                        leadingVertexStep = scopedStep;
                    } else if (vs.returnsVertex()) {
                        final VertexStep<Edge> edgeStep = new VertexStep<>(traversal, Edge.class, vs.getDirection(), vs.getEdgeLabels());
                        // When the incoming vertex stream is already validated against state.exactBounds,
                        // checking only the edge's own lifetime here (while vertexWindow checks the target
                        // vertex immediately after vertexStep) avoids redundant outV/inV property reads
                        // and throwaway TemporalEdge allocations on external storage providers.
                        final Step<Edge, Edge> edgeWindow = isSourceVertexAlreadyWindowed(vs)
                                ? new TemporalEdgeSelfWindowStep(traversal, state.exactBounds)
                                : new WindowStep<>(traversal, state.exactBounds);
                        final Step<Edge, Vertex> vertexStep = vs.getDirection() == Direction.BOTH
                                ? new EdgeOtherVertexStep(traversal)
                                : new EdgeVertexStep(traversal, vs.getDirection().opposite());
                        final WindowStep<Vertex> vertexWindow = new WindowStep<>(traversal, state.exactBounds);

                        TraversalHelper.replaceStep((Step) vs, (Step) edgeStep, traversal);
                        TraversalHelper.insertAfterStep(edgeWindow, edgeStep, traversal);
                        TraversalHelper.insertAfterStep(vertexStep, edgeWindow, traversal);
                        final Step<Vertex, Vertex> barrier = new NoOpBarrierStep<>(traversal, 2500);
                        TraversalHelper.insertAfterStep(barrier, vertexStep, traversal);
                        TraversalHelper.insertAfterStep(vertexWindow, barrier, traversal);
                        TraversalHelper.copyLabels(vs, vertexWindow, true);
                        leadingVertexStep = edgeStep;
                    } else {
                        if (isSourceVertexAlreadyWindowed(vs) && vs.getNextStep() instanceof CountGlobalStep) {
                            if (vs.getDirection() == Direction.OUT || vs.getDirection() == Direction.IN) {
                                final Step<Edge, Edge> edgeWindow = new TemporalEdgeSelfWindowStep(traversal, state.exactBounds);
                                final Step<Edge, Vertex> targetStep = new EdgeVertexStep(traversal, vs.getDirection().opposite());
                                final Step<Vertex, Vertex> barrier = new NoOpBarrierStep<>(traversal, 2500);
                                final Step<Vertex, Vertex> targetWindow = new TemporalUnwrappedWindowStep<>(traversal, state.exactBounds);
                                TraversalHelper.insertAfterStep(edgeWindow, (Step) vs, traversal);
                                TraversalHelper.insertAfterStep(targetStep, edgeWindow, traversal);
                                TraversalHelper.insertAfterStep(barrier, targetStep, traversal);
                                TraversalHelper.insertAfterStep(targetWindow, barrier, traversal);
                                TraversalHelper.copyLabels(vs, targetWindow, true);
                            } else {
                                final Step edgeWindow = new TemporalIncidentEdgeWindowStep(traversal, state.exactBounds, vs.getDirection());
                                TraversalHelper.insertAfterStep(edgeWindow, (Step) vs, traversal);
                                TraversalHelper.copyLabels(vs, edgeWindow, true);
                            }
                        } else {
                            insertWindowAfter(traversal, step, state.exactBounds);
                        }
                    }
                    // If the preceding WindowStep/AtTimeStep feeds directly into this statically-rewritten
                    // VertexStep without labels or path tracking, replace it with a non-wrapping guard so
                    // external provider batch steps (e.g. JanusGraphMultiQueryStep) receive native provider
                    // vertices instead of WrappedVertex decorators.
                    if (!state.dynamicScope && !preserveExactPathSteps) {
                        unwrapLeadingWindowForProviderBatching(traversal, leadingVertexStep, state.exactBounds);
                    }
                } else if (step instanceof EdgeVertexStep || step instanceof EdgeOtherVertexStep) {
                    if (!state.dynamicScope) {
                        insertWindowAfter(traversal, step, state.exactBounds);
                    }
                } else if (step instanceof PropertiesStep) {
                    final PropertiesStep<?> ps = (PropertiesStep<?>) step;
                    if (state.dynamicScope || (preserveExactPathSteps && ps.getReturnType() == PropertyType.VALUE)) {
                        final Step scopedStep = new TemporalScopedPropertiesStep<>(traversal, ps.getReturnType(), ps.getPropertyKeys());
                        TraversalHelper.replaceStep((Step) ps, scopedStep, traversal);
                        TraversalHelper.copyLabels(ps, scopedStep, true);
                    } else if (ps.getReturnType() == PropertyType.VALUE) {
                        final Step propStep = new PropertiesStep<>(traversal, PropertyType.PROPERTY, ps.getPropertyKeys());
                        final Step propWindow = new WindowStep<>(traversal, state.exactBounds);
                        final Step valStep = new PropertyValueStep<>(traversal);
                        TraversalHelper.replaceStep((Step) ps, propStep, traversal);
                        TraversalHelper.insertAfterStep(propWindow, propStep, traversal);
                        TraversalHelper.insertAfterStep(valStep, propWindow, traversal);
                        TraversalHelper.copyLabels(ps, valStep, true);
                    } else {
                        insertWindowAfter(traversal, step, state.exactBounds);
                    }
                } else if (step instanceof HasStep && needsScopedHasWrapper((HasStep<?>) step)) {
                    final HasStep<?> hs = (HasStep<?>) step;
                    final Step scopedHas = new TemporalScopedHasStep<>(traversal, hs.getHasContainers());
                    TraversalHelper.replaceStep((Step) hs, scopedHas, traversal);
                    TraversalHelper.copyLabels(hs, scopedHas, true);
                }
            }

            if (step instanceof TraversalParent && !(step instanceof VertexProgramStep)) {
                final TraversalParent parent = (TraversalParent) step;
                final OltpScopeState incomingState = state;
                final List<OltpScopeState> globalOutStates = new ArrayList<>();
                for (final Traversal.Admin<?, ?> child : parent.getGlobalChildren()) {
                    globalOutStates.add(rewriteProviderOltpTraversal(child, incomingState, preserveExactPathSteps));
                }
                final List<OltpScopeState> localOutStates = new ArrayList<>();
                for (final Traversal.Admin<?, ?> child : parent.getLocalChildren()) {
                    localOutStates.add(rewriteProviderOltpTraversal(child, incomingState, preserveExactPathSteps));
                }

                if (step instanceof UnionStep || step instanceof CoalesceStep) {
                    final List<OltpScopeState> branchStates = !globalOutStates.isEmpty() ? globalOutStates : localOutStates;
                    if (!branchStates.isEmpty()) {
                        OltpScopeState merged = branchStates.get(0);
                        for (int i = 1; i < branchStates.size(); i++) {
                            merged = OltpScopeState.merge(merged, branchStates.get(i));
                        }
                        state = merged;
                    }
                } else if (step instanceof OptionalStep) {
                    OltpScopeState merged = incomingState;
                    for (final OltpScopeState childOut : globalOutStates) {
                        merged = OltpScopeState.merge(merged, childOut);
                    }
                    for (final OltpScopeState childOut : localOutStates) {
                        merged = OltpScopeState.merge(merged, childOut);
                    }
                    state = merged;
                } else if (step instanceof BranchStep) {
                    if (!globalOutStates.isEmpty()) {
                        OltpScopeState merged = globalOutStates.get(0);
                        for (int i = 1; i < globalOutStates.size(); i++) {
                            merged = OltpScopeState.merge(merged, globalOutStates.get(i));
                        }
                        state = merged;
                    }
                } else if (step instanceof RepeatStep) {
                    final RepeatStep<?> rs = (RepeatStep<?>) step;
                    final Traversal.Admin<?, ?> repeatChild = rs.getGlobalChildren().isEmpty() ? null : rs.getGlobalChildren().get(0);
                    if (repeatChild != null && (TraversalHelper.hasStepOfAssignableClassRecursively(WindowStep.class, repeatChild)
                            || TraversalHelper.hasStepOfAssignableClassRecursively(AtTimeStep.class, repeatChild))) {
                        state = OltpScopeState.DYNAMIC;
                    }
                } else if (step instanceof LocalStep && !localOutStates.isEmpty()) {
                    state = localOutStates.get(0);
                }
            }
        }
        return state;
    }

    private static boolean needsScopedHasWrapper(final HasStep<?> hasStep) {
        for (final HasContainer hc : hasStep.getHasContainers()) {
            final String key = hc.getKey();
            if (key == null
                    || T.id.getAccessor().equals(key)
                    || T.label.getAccessor().equals(key)
                    || T.key.getAccessor().equals(key)
                    || T.value.getAccessor().equals(key)
                    || Lifetime.TEMPORAL_INTERVALS.equals(key)
                    || Lifetime.START_TIME.equals(key)
                    || Lifetime.END_TIME.equals(key)) {
                continue;
            }
            return true;
        }
        return false;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void insertWindowAfter(final Traversal.Admin<?, ?> traversal, final Step<?, ?> step, final Lifetime bounds) {
        final Step<?, ?> nextStep = step.getNextStep();
        if (nextStep instanceof WindowStep && bounds.equals(((WindowStep<?>) nextStep).getWindow())) {
            return;
        }
        final Step windowStep = new WindowStep<>(traversal, bounds);
        TraversalHelper.insertAfterStep(windowStep, (Step) step, traversal);
        TraversalHelper.copyLabels(step, windowStep, true);
    }

    /**
     * Checks whether the step immediately preceding {@code vs} (walking back past pure filter steps)
     * is guaranteed to have already validated the source vertex against the active temporal window.
     */
    private static boolean isSourceVertexAlreadyWindowed(final Step<?, ?> vs) {
        Step<?, ?> prev = vs.getPreviousStep();
        while (prev instanceof FilterStep) {
            if (prev instanceof WindowStep || prev instanceof AtTimeStep || prev instanceof TemporalUnwrappedWindowStep) {
                return true;
            }
            prev = prev.getPreviousStep();
        }
        return false;
    }

    /**
     * When a {@link WindowStep} or {@link AtTimeStep} feeds directly into a statically-rewritten
     * {@link VertexStep} on an external provider (with no step labels and no path tracking), replace it
     * with {@link TemporalUnwrappedWindowStep} so native provider vertices flow unwrapped into provider
     * multi-query batch steps (e.g., {@code JanusGraphMultiQueryStep}).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void unwrapLeadingWindowForProviderBatching(final Traversal.Admin<?, ?> traversal,
                                                               final Step<?, ?> vertexStep,
                                                               final Lifetime exactBounds) {
        final Step<?, ?> prev = vertexStep.getPreviousStep();
        if (prev == null || !prev.getLabels().isEmpty()) {
            return;
        }
        if (prev instanceof WindowStep || prev instanceof AtTimeStep) {
            TraversalHelper.replaceStep((Step) prev, new TemporalUnwrappedWindowStep<>(traversal, exactBounds), traversal);
        }
    }

    /**
     * Non-wrapping temporal window filter used ahead of statically-rewritten {@link VertexStep}s on
     * external storage providers so provider multi-query batching steps observe native provider vertices.
     * Any incoming {@link TemporalElement} decorator scope is intersected with {@code window} before
     * validating and unwrapping to the underlying provider element.
     */
    public static final class TemporalUnwrappedWindowStep<S> extends FilterStep<S> {
        private final Lifetime window;

        public TemporalUnwrappedWindowStep(final Traversal.Admin traversal, final Lifetime window) {
            super(traversal);
            this.window = Objects.requireNonNull(window, "Temporal window cannot be null");
        }

        @Override
        @SuppressWarnings("unchecked")
        protected boolean filter(final Traverser.Admin<S> traverser) {
            final S current = traverser.get();
            if (!(current instanceof Element)) {
                return true;
            }
            final Element element = (Element) current;
            final Element unwrappedTemporal = Lifetime.unwrapTemporalElement(element);
            final Element baseElement = Lifetime.unwrapElement(unwrappedTemporal);
            final Lifetime effectiveScope;
            if (element != unwrappedTemporal && element instanceof TemporalElement) {
                final java.util.Optional<Lifetime> intersectOpt = LifetimeHelper.intersection(
                        ((TemporalElement) element).getLifetime(), this.window);
                if (!intersectOpt.isPresent()) {
                    return false;
                }
                effectiveScope = intersectOpt.get();
            } else {
                effectiveScope = this.window;
            }
            if (!LifetimeHelper.isAliveDuring(baseElement, effectiveScope)) {
                return false;
            }
            if (element != unwrappedTemporal) {
                traverser.set((S) unwrappedTemporal);
            }
            return true;
        }

        public Lifetime getWindow() {
            return this.window;
        }

        @Override
        public Set<TraverserRequirement> getRequirements() {
            return Collections.singleton(TraverserRequirement.OBJECT);
        }

        @Override
        public String toString() {
            return StringFactory.stepString(this, this.window);
        }

        @Override
        public int hashCode() {
            return Objects.hash(super.hashCode(), this.window);
        }

        @Override
        public boolean equals(final Object o) {
            if (this == o) return true;
            if (!(o instanceof TemporalUnwrappedWindowStep)) return false;
            final TemporalUnwrappedWindowStep<?> that = (TemporalUnwrappedWindowStep<?>) o;
            return super.equals(o) && this.window.equals(that.window);
        }
    }

    /**
     * Lightweight incident-edge window filter used after {@code AdjacentToIncidentStrategy} rewrites
     * {@code window(w).out().count()} into {@code window(w).outE().count()} on external providers.
     * Because the source vertex was already verified by the active vertex window, this step validates
     * only the edge's own lifetime and the target endpoint vertex without re-reading the source vertex
     * or allocating throwaway {@code TemporalEdge} decorators.
     */
    public static final class TemporalIncidentEdgeWindowStep extends FilterStep<Edge> {
        private final Lifetime window;
        private final Direction direction;

        public TemporalIncidentEdgeWindowStep(final Traversal.Admin traversal, final Lifetime window, final Direction direction) {
            super(traversal);
            this.window = Objects.requireNonNull(window, "Temporal window cannot be null");
            this.direction = Objects.requireNonNull(direction, "Direction cannot be null");
        }

        @Override
        protected boolean filter(final Traverser.Admin<Edge> traverser) {
            final Edge edge = traverser.get();
            if (edge == null || !LifetimeHelper.isElementAlive(edge, this.window)) {
                return false;
            }
            if (this.direction == Direction.OUT) {
                return LifetimeHelper.isElementAlive(edge.inVertex(), this.window);
            } else if (this.direction == Direction.IN) {
                return LifetimeHelper.isElementAlive(edge.outVertex(), this.window);
            }
            return LifetimeHelper.isElementAlive(edge.outVertex(), this.window)
                    && LifetimeHelper.isElementAlive(edge.inVertex(), this.window);
        }

        @Override
        public Set<TraverserRequirement> getRequirements() {
            return Collections.singleton(TraverserRequirement.OBJECT);
        }

        @Override
        public String toString() {
            return StringFactory.stepString(this, this.direction, this.window);
        }

        @Override
        public int hashCode() {
            return Objects.hash(super.hashCode(), this.direction, this.window);
        }

        @Override
        public boolean equals(final Object o) {
            if (this == o) return true;
            if (!(o instanceof TemporalIncidentEdgeWindowStep)) return false;
            final TemporalIncidentEdgeWindowStep that = (TemporalIncidentEdgeWindowStep) o;
            return super.equals(o) && this.direction == that.direction && this.window.equals(that.window);
        }
    }

    /**
     * Lightweight edge-only window filter inserted by {@link TemporalGraphViewStrategy} between
     * {@code VertexStep(Edge)} and {@code EdgeVertexStep} when both incident vertices are validated
     * by adjacent vertex-level {@link WindowStep}s and the intermediate edge is not exposed to path tracking.
     */
    public static final class TemporalEdgeSelfWindowStep extends FilterStep<Edge> {
        private final Lifetime window;

        public TemporalEdgeSelfWindowStep(final Traversal.Admin traversal, final Lifetime window) {
            super(traversal);
            this.window = Objects.requireNonNull(window, "Temporal window cannot be null");
        }

        @Override
        protected boolean filter(final Traverser.Admin<Edge> traverser) {
            final Edge edge = traverser.get();
            return edge != null && LifetimeHelper.isElementAlive(edge, this.window);
        }

        public Lifetime getWindow() {
            return this.window;
        }

        @Override
        public Set<TraverserRequirement> getRequirements() {
            return Collections.singleton(TraverserRequirement.OBJECT);
        }

        @Override
        public String toString() {
            return StringFactory.stepString(this, this.window);
        }

        @Override
        public int hashCode() {
            return Objects.hash(super.hashCode(), this.window);
        }

        @Override
        public boolean equals(final Object o) {
            if (this == o) return true;
            if (!(o instanceof TemporalEdgeSelfWindowStep)) return false;
            final TemporalEdgeSelfWindowStep that = (TemporalEdgeSelfWindowStep) o;
            return super.equals(o) && this.window.equals(that.window);
        }
    }

    /**
     * Provider-opaque vertex navigation step used under heterogeneous dynamic temporal scopes
     * (e.g., after {@code union(window(w1), window(w2))}) on external providers so storage-native
     * provider steps cannot unwrap {@link org.apache.tinkerpop.gremlin.structure.temporal.TemporalVertex}
     * and lose per-traverser temporal scope.
     */
    public static final class TemporalScopedVertexStep<E extends Element> extends FlatMapStep<Vertex, E> {
        private final Class<E> returnClass;
        private final Direction direction;
        private final String[] edgeLabels;

        public TemporalScopedVertexStep(final Traversal.Admin traversal, final Class<E> returnClass,
                                        final Direction direction, final String... edgeLabels) {
            super(traversal);
            this.returnClass = returnClass;
            this.direction = direction;
            this.edgeLabels = edgeLabels;
        }

        @Override
        @SuppressWarnings("unchecked")
        protected Iterator<E> flatMap(final Traverser.Admin<Vertex> traverser) {
            final Vertex v = traverser.get();
            return Vertex.class.isAssignableFrom(this.returnClass)
                    ? (Iterator<E>) v.vertices(this.direction, this.edgeLabels)
                    : (Iterator<E>) v.edges(this.direction, this.edgeLabels);
        }

        @Override
        public Set<TraverserRequirement> getRequirements() {
            return Collections.singleton(TraverserRequirement.OBJECT);
        }

        @Override
        public String toString() {
            return StringFactory.stepString(this, this.direction, Arrays.asList(this.edgeLabels),
                    this.returnClass.getSimpleName().toLowerCase());
        }

        @Override
        public int hashCode() {
            return Objects.hash(super.hashCode(), this.direction, this.returnClass, Arrays.hashCode(this.edgeLabels));
        }
    }

    /**
     * Provider-opaque property read step used under heterogeneous dynamic temporal scopes on external providers.
     */
    public static final class TemporalScopedPropertiesStep<E> extends FlatMapStep<Element, E> {
        private final PropertyType returnType;
        private final String[] propertyKeys;

        public TemporalScopedPropertiesStep(final Traversal.Admin traversal, final PropertyType returnType,
                                            final String... propertyKeys) {
            super(traversal);
            this.returnType = returnType;
            this.propertyKeys = propertyKeys;
        }

        @Override
        @SuppressWarnings("unchecked")
        protected Iterator<E> flatMap(final Traverser.Admin<Element> traverser) {
            final Element el = traverser.get();
            return this.returnType == PropertyType.VALUE
                    ? el.values(this.propertyKeys)
                    : (Iterator<E>) el.properties(this.propertyKeys);
        }

        @Override
        public Set<TraverserRequirement> getRequirements() {
            return Collections.singleton(TraverserRequirement.OBJECT);
        }

        @Override
        public String toString() {
            return StringFactory.stepString(this, Arrays.asList(this.propertyKeys), this.returnType.name().toLowerCase());
        }

        @Override
        public int hashCode() {
            return Objects.hash(super.hashCode(), this.returnType, Arrays.hashCode(this.propertyKeys));
        }
    }

    /**
     * Provider-opaque {@code has()} filter step used under active temporal views on external providers so
     * provider multi-query {@code HasStep} optimizations (e.g. {@code JanusGraphHasStep}) cannot unwrap
     * {@link org.apache.tinkerpop.gremlin.structure.temporal.TemporalVertex} and bypass vertex-property lifetimes.
     */
    public static final class TemporalScopedHasStep<S extends Element> extends FilterStep<S> {
        private List<HasContainer> hasContainers;

        public TemporalScopedHasStep(final Traversal.Admin traversal, final List<HasContainer> hasContainers) {
            super(traversal);
            this.hasContainers = new ArrayList<>(hasContainers);
        }

        @Override
        protected boolean filter(final Traverser.Admin<S> traverser) {
            return HasContainer.testAll(traverser.get(), this.hasContainers);
        }

        @Override
        public Set<TraverserRequirement> getRequirements() {
            return Collections.singleton(TraverserRequirement.OBJECT);
        }

        @Override
        public TemporalScopedHasStep<S> clone() {
            final TemporalScopedHasStep<S> clone = (TemporalScopedHasStep<S>) super.clone();
            clone.hasContainers = new ArrayList<>(this.hasContainers.size());
            for (final HasContainer hc : this.hasContainers) {
                clone.hasContainers.add(hc.clone());
            }
            return clone;
        }

        @Override
        public String toString() {
            return StringFactory.stepString(this, this.hasContainers);
        }

        @Override
        public int hashCode() {
            return super.hashCode() ^ this.hasContainers.hashCode();
        }
    }
}
