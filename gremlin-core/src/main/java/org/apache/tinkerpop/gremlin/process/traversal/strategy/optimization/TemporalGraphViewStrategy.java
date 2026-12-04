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
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.UnionStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.AtTimeStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.WindowStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.CoalesceStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.EdgeOtherVertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.EdgeVertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalHelper;
import org.apache.tinkerpop.gremlin.process.computer.Computer;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;

import java.util.Collections;
import java.util.Date;
import java.util.ArrayList;
import java.util.List;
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
    private static final Set<Class<? extends OptimizationStrategy>> PRIORS =
            Collections.singleton(IncidentToAdjacentStrategy.class);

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
                rewriteVertexMoves(traversal, null);
            }
            return;
        }

        // Fast-path: no OLAP step → nothing to do.
        if (!TraversalHelper.hasStepOfAssignableClass(VertexProgramStep.class, traversal)) return;

        if (hasTemporalViewStep) {
            rewriteVertexMoves(traversal, null);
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
            } else if (step instanceof UnionStep || step instanceof CoalesceStep) {
                state = advanceBranchState((TraversalParent) step, state);
            } else if (step instanceof TraversalVertexProgramStep) {
                final TraversalVertexProgramStep tvpStep = (TraversalVertexProgramStep) step;
                final WindowState inherited = state;
                final boolean hasMidGraphStep = hasMidTraversalGraphStep(tvpStep);
                for (final Traversal.Admin<?, ?> child : tvpStep.getGlobalChildren()) {
                    state = advanceWindowState(child, state);
                }
                if (inherited.activeWindow != null) {
                    if (!hasMidGraphStep) {
                        tvpStep.setComputer(applyTemporalFilterToComputer(
                                tvpStep.getComputer(), inherited.activeWindow, inherited.singleAtTimeInstant));
                    }
                    for (final Traversal.Admin<?, ?> child : tvpStep.getGlobalChildren()) {
                        rewriteVertexMoves(child, inherited.activeWindow);
                    }
                }
            } else if (step instanceof VertexProgramStep) {
                final VertexProgramStep vpStep = (VertexProgramStep) step;
                if (vpStep.isPrecededByMidTraversalGraphStep()) {
                    state = WindowState.UNWINDOWED;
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

    private static final class WindowState {
        static final WindowState UNWINDOWED = new WindowState(null, 0, null);

        final Lifetime activeWindow;
        final int temporalStepCount;
        final Date singleAtTimeInstant;

        WindowState(final Lifetime activeWindow, final int temporalStepCount, final Date singleAtTimeInstant) {
            this.activeWindow = activeWindow;
            this.temporalStepCount = temporalStepCount;
            this.singleAtTimeInstant = singleAtTimeInstant;
        }

        WindowState withWindow(final Lifetime w) {
            final Lifetime next = this.activeWindow == null ? w : this.activeWindow.intersection(w);
            return new WindowState(next, this.temporalStepCount + 1, null);
        }

        WindowState withAtTime(final Date inst) {
            final Lifetime pt = Lifetime.from(inst, inst);
            final Lifetime next = this.activeWindow == null ? pt : this.activeWindow.intersection(pt);
            final int nextCount = this.temporalStepCount + 1;
            return new WindowState(next, nextCount, nextCount == 1 ? inst : null);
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
            } else if (step instanceof UnionStep || step instanceof CoalesceStep) {
                state = advanceBranchState((TraversalParent) step, state);
            }
        }
        return state;
    }

    private static WindowState advanceBranchState(final TraversalParent parent, final WindowState incoming) {
        final List<Traversal.Admin<Object, Object>> branches = !parent.getGlobalChildren().isEmpty()
                ? parent.getGlobalChildren()
                : parent.getLocalChildren();
        if (branches.isEmpty()) {
            return incoming;
        }
        Lifetime unionWindow = null;
        boolean allEqual = true;
        int totalSteps = 0;
        Date sharedAtTime = null;
        boolean first = true;
        for (final Traversal.Admin<?, ?> branch : branches) {
            final WindowState branchOut = advanceWindowState(branch, incoming);
            if (branchOut.activeWindow == null) {
                return WindowState.UNWINDOWED;
            }
            if (first) {
                unionWindow = branchOut.activeWindow;
                totalSteps = branchOut.temporalStepCount;
                sharedAtTime = branchOut.singleAtTimeInstant;
                first = false;
            } else {
                if (!unionWindow.equals(branchOut.activeWindow)) {
                    allEqual = false;
                }
                unionWindow = unionWindow.union(branchOut.activeWindow);
                totalSteps += branchOut.temporalStepCount;
                if (sharedAtTime == null || !sharedAtTime.equals(branchOut.singleAtTimeInstant)) {
                    sharedAtTime = null;
                }
            }
        }
        if (parent instanceof CoalesceStep && !allEqual) {
            return WindowState.UNWINDOWED;
        }
        return new WindowState(unionWindow, Math.max(1, totalSteps), sharedAtTime);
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

    private void rewriteVertexMoves(final Traversal.Admin<?, ?> traversal, final Lifetime inheritedBounds) {
        Lifetime currentBounds = inheritedBounds;
        final List<Step> originalSteps = new ArrayList<>(traversal.getSteps());
        if (currentBounds != null && !originalSteps.isEmpty() && originalSteps.get(0) instanceof GraphStep
                && ((GraphStep<?, ?>) originalSteps.get(0)).isStartStep()) {
            rewriteVertexMove(traversal, (Step<?, Vertex>) originalSteps.get(0), currentBounds);
        }

        for (final Step<?, ?> step : originalSteps) {
            if (step instanceof GraphStep && !((GraphStep<?, ?>) step).isStartStep()) {
                currentBounds = null;
            } else if (step instanceof WindowStep) {
                final Lifetime stepBounds = ((WindowStep<?>) step).getWindow();
                currentBounds = currentBounds == null ? stepBounds : currentBounds.intersection(stepBounds);
            } else if (step instanceof AtTimeStep) {
                final Date instant = ((AtTimeStep<?>) step).getInstant();
                final Lifetime stepBounds = Lifetime.from(instant, instant);
                currentBounds = currentBounds == null ? stepBounds : currentBounds.intersection(stepBounds);
            } else if (currentBounds != null && ((step instanceof VertexStep && ((VertexStep<?>) step).returnsVertex())
                    || step instanceof EdgeVertexStep || step instanceof EdgeOtherVertexStep)) {
                rewriteVertexMove(traversal, (Step<?, Vertex>) step, currentBounds);
            }

            if (step instanceof TraversalParent && !(step instanceof VertexProgramStep)) {
                final TraversalParent parent = (TraversalParent) step;
                final Lifetime incomingBounds = currentBounds;
                // Only global children (e.g. repeat, union, choose, optional, coalesce) can cross
                // partitions on GraphComputer; injecting WindowStep after VertexStep inside a local
                // child violates ComputerVerificationStrategy's local star-graph constraint.
                for (final Traversal.Admin<?, ?> child : parent.getGlobalChildren()) {
                    rewriteVertexMoves(child, incomingBounds);
                }
                if (step instanceof UnionStep || step instanceof CoalesceStep) {
                    currentBounds = advanceBranchState(parent,
                            incomingBounds == null ? WindowState.UNWINDOWED : new WindowState(incomingBounds, 1, null)).activeWindow;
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
}
