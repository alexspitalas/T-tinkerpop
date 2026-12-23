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
package org.apache.tinkerpop.gremlin.tinkergraph.process.traversal.step.sideEffect;

import org.apache.tinkerpop.gremlin.process.traversal.Compare;
import org.apache.tinkerpop.gremlin.process.traversal.GremlinTypeErrorException;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Temporal;
import org.apache.tinkerpop.gremlin.process.traversal.TemporalP;
import org.apache.tinkerpop.gremlin.process.traversal.step.HasContainerHolder;
import org.apache.tinkerpop.gremlin.process.traversal.step.Mutating;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.AllenFilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.AtTimeStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.FilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.RangeGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.WindowStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.NoOpBarrierStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer;
import org.apache.tinkerpop.gremlin.process.traversal.util.AndP;
import org.apache.tinkerpop.gremlin.process.traversal.util.ConnectiveP;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalHelper;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.Graph;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedIntervalRelation;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;
import org.apache.tinkerpop.gremlin.structure.util.CloseableIterator;
import org.apache.tinkerpop.gremlin.structure.util.StringFactory;
import org.apache.tinkerpop.gremlin.tinkergraph.process.traversal.strategy.optimization.TemporalIndexOptimizationStrategy;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.AbstractTinkerGraph;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TemporalTinkerIndex;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerGraphIterator;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerIndexHelper;
import org.apache.tinkerpop.gremlin.util.LifetimeHelper;
import org.apache.tinkerpop.gremlin.util.iterator.IteratorUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * @author Marko A. Rodriguez (http://markorodriguez.com)
 * @author Pieter Martin
 */
public final class TinkerGraphStep<S, E extends Element> extends GraphStep<S, E> implements HasContainerHolder, AutoCloseable {

    private List<HasContainer> hasContainers = new ArrayList<>();
    private boolean temporalIndexEnabled = false;
    private boolean temporalCostBased = true;
    private double temporalCostRatio = TemporalIndexOptimizationStrategy.DEFAULT_COST_RATIO;
    private double temporalIntervalCost = TemporalIndexOptimizationStrategy.DEFAULT_INTERVAL_COST;
    private boolean lastExecutionUsedTemporalIndex = false;
    /**
     * List of iterators opened by this step.
     */
    private List<Iterator> iterators = new ArrayList<>();

    public void enableTemporalIndex() {
        enableTemporalIndex(true, TemporalIndexOptimizationStrategy.DEFAULT_COST_RATIO,
                TemporalIndexOptimizationStrategy.DEFAULT_INTERVAL_COST);
    }

    public void enableTemporalIndex(final boolean costBased, final double costRatio) {
        enableTemporalIndex(costBased, costRatio, TemporalIndexOptimizationStrategy.DEFAULT_INTERVAL_COST);
    }

    public void enableTemporalIndex(final boolean costBased, final double costRatio, final double intervalCost) {
        this.temporalIndexEnabled = true;
        this.temporalCostBased = costBased;
        this.temporalCostRatio = costRatio;
        this.temporalIntervalCost = intervalCost;
    }

    public boolean isTemporalIndexEnabled() {
        return this.temporalIndexEnabled;
    }

    public boolean isTemporalCostBased() {
        return this.temporalCostBased;
    }

    public double getTemporalCostRatio() {
        return this.temporalCostRatio;
    }

    public boolean wasLastExecutionTemporalIndexed() {
        return this.lastExecutionUsedTemporalIndex;
    }

    public TinkerGraphStep(final GraphStep<S, E> originalGraphStep) {
        super(originalGraphStep.getTraversal(), originalGraphStep.getReturnClass(), originalGraphStep.isStartStep(), originalGraphStep.getIds());
        originalGraphStep.getLabels().forEach(this::addLabel);
        originalGraphStep.getAllenFilterSteps().forEach(this::addAllenFilterStep);

        // we used to only setIteratorSupplier() if there were no ids OR the first id was instanceof Element,
        // but that allowed the filter in g.V(v).has('k','v') to be ignored.  this created problems for
        // PartitionStrategy which wants to prevent someone from passing "v" from one TraversalSource to
        // another TraversalSource using a different partition
        this.setIteratorSupplier(() -> (Iterator<E>) (Vertex.class.isAssignableFrom(this.returnClass) ? this.vertices() : this.edges()));
    }

    @Override
    protected boolean isAllenFilteredByIterator() {
        return true;
    }

    @Override
    public boolean supportsAllenFilterPushdown() {
        return true;
    }

    private Iterator<? extends Edge> edges() {
        final AbstractTinkerGraph graph = (AbstractTinkerGraph) this.getTraversal().getGraph().get();
        final Lifetime nextViewWindow = findNextTemporalViewWindow();
        recordTransactionalTemporalFilters(graph, Edge.class, nextViewWindow);
        this.lastExecutionUsedTemporalIndex = false;
        Iterator<? extends Edge> iterator;
        // ids are present, filter on them first
        if (null == this.ids)
            iterator = Collections.emptyIterator();
        else if (this.ids.length > 0)
            iterator = this.iteratorList(graph.edges(this.ids), nextViewWindow);
        else {
            final HasContainer exactEqContainer = getExactEqualityIndexKey(graph, Edge.class);
            if (null != exactEqContainer) {
                iterator = this.iteratorList((Iterator<Edge>) (Iterator) TinkerIndexHelper.queryEdgeIndex(
                        graph, exactEqContainer.getKey(), exactEqContainer.getPredicate().getBiPredicate(), exactEqContainer.getPredicate().getValue()).iterator(), nextViewWindow);
            } else {
                final TemporalProbePlan plan = selectTemporalProbePlan(graph, Edge.class, nextViewWindow);
                if (plan != null) {
                    this.lastExecutionUsedTemporalIndex = true;
                    iterator = this.iteratorList(executeEdgeTemporalProbe(graph, plan), nextViewWindow);
                } else {
                    iterator = this.iteratorList(graph.edges(), nextViewWindow);
                }
            }
        }

        iterators.add(iterator);

        return iterator;
    }

    private Iterator<? extends Vertex> vertices() {
        final AbstractTinkerGraph graph = (AbstractTinkerGraph) this.getTraversal().getGraph().get();
        final Lifetime nextViewWindow = findNextTemporalViewWindow();
        recordTransactionalTemporalFilters(graph, Vertex.class, nextViewWindow);
        this.lastExecutionUsedTemporalIndex = false;
        Iterator<? extends Vertex> iterator;
        // ids are present, filter on them first
        if (null == this.ids)
            iterator = Collections.emptyIterator();
        else if (this.ids.length > 0)
            iterator = this.iteratorList(graph.vertices(this.ids), nextViewWindow);
        else {
            final HasContainer exactEqContainer = getExactEqualityIndexKey(graph, Vertex.class);
            if (null != exactEqContainer) {
                iterator = this.iteratorList((Iterator<Vertex>) (Iterator) TinkerIndexHelper.queryVertexIndex(
                        graph, exactEqContainer.getKey(), exactEqContainer.getPredicate().getBiPredicate(), exactEqContainer.getPredicate().getValue()).iterator(), nextViewWindow);
            } else {
                final TemporalProbePlan plan = selectTemporalProbePlan(graph, Vertex.class, nextViewWindow);
                if (plan != null) {
                    this.lastExecutionUsedTemporalIndex = true;
                    iterator = this.iteratorList(executeVertexTemporalProbe(graph, plan), nextViewWindow);
                } else {
                    iterator = this.iteratorList(graph.vertices(), nextViewWindow);
                }
            }
        }

        iterators.add(iterator);

        return iterator;
    }

    private static final class TemporalProbePlan {
        final String key;
        final Temporal temporalOp;
        final Temporal.Quantifier quantifier;
        final GeneralizedIntervalRelation convexRelation;
        final Object queryValue;
        final int estimatedCandidates;

        TemporalProbePlan(final String key, final Temporal temporalOp, final Temporal.Quantifier quantifier,
                          final GeneralizedIntervalRelation convexRelation,
                          final Object queryValue, final int estimatedCandidates) {
            this.key = key;
            this.temporalOp = temporalOp;
            this.quantifier = quantifier != null ? quantifier : Temporal.Quantifier.ALL;
            this.convexRelation = convexRelation;
            this.queryValue = queryValue;
            this.estimatedCandidates = estimatedCandidates;
        }
    }

    @SuppressWarnings("unchecked")
    private Iterator<Edge> executeEdgeTemporalProbe(final AbstractTinkerGraph graph, final TemporalProbePlan plan) {
        if (plan.convexRelation != null) {
            return (Iterator<Edge>) (Iterator) TinkerIndexHelper.queryEdgeConvexIndex(
                    graph, plan.key, plan.convexRelation, plan.queryValue, plan.quantifier).iterator();
        }
        return (Iterator<Edge>) (Iterator) TinkerIndexHelper.queryEdgeIndex(
                graph, plan.key, plan.temporalOp, plan.queryValue, plan.quantifier).iterator();
    }

    @SuppressWarnings("unchecked")
    private Iterator<Vertex> executeVertexTemporalProbe(final AbstractTinkerGraph graph, final TemporalProbePlan plan) {
        if (plan.convexRelation != null) {
            return (Iterator<Vertex>) (Iterator) TinkerIndexHelper.queryVertexConvexIndex(
                    graph, plan.key, plan.convexRelation, plan.queryValue, plan.quantifier).iterator();
        }
        return (Iterator<Vertex>) (Iterator) TinkerIndexHelper.queryVertexIndex(
                graph, plan.key, plan.temporalOp, plan.queryValue, plan.quantifier).iterator();
    }

    private HasContainer getExactEqualityIndexKey(final AbstractTinkerGraph graph,
                                                  final Class<? extends Element> indexedClass) {
        final Set<String> indexedKeys = graph.getIndexedKeys(indexedClass);
        for (final HasContainer c : this.hasContainers) {
            if (c.getPredicate().getBiPredicate() == Compare.eq && indexedKeys.contains(c.getKey())) {
                return c;
            }
        }
        return null;
    }

    /**
     * Selects the lowest-cost temporal index probe across eligible {@link HasContainer} predicates, folded
     * {@link AllenFilterStep}s, and a leading {@code atTime}/{@code window} view. When cost-based routing is
     * active, returns {@code null} (selecting a pushed-down sequential scan) whenever
     * {@code estimatedCandidates * temporalCostRatio >= totalElements}.
     */
    private TemporalProbePlan selectTemporalProbePlan(final AbstractTinkerGraph graph,
                                                      final Class<? extends Element> indexedClass,
                                                      final Lifetime nextViewWindow) {
        final Set<String> indexedKeys = graph.getIndexedKeys(indexedClass);
        if (indexedKeys.isEmpty()) {
            return null;
        }

        TemporalProbePlan best = null;

        // 1. Eligible temporal HasContainers (including convex TemporalP.between)
        for (final HasContainer c : this.hasContainers) {
            if (!indexedKeys.contains(c.getKey())) {
                continue;
            }
            final P<?> pred = c.getPredicate();
            if (pred instanceof TemporalP && ((TemporalP) pred).isNegated()) {
                continue;
            }
            if (pred instanceof TemporalP && ((TemporalP) pred).getGeneralizedIntervalRelation() != null) {
                final GeneralizedIntervalRelation conv = ((TemporalP) pred).getGeneralizedIntervalRelation();
                if (TinkerIndexHelper.canQueryTemporallyConvex(graph, indexedClass, conv)) {
                    final Temporal.Quantifier q = ((TemporalP) pred).getQuantifier();
                    final int est = TinkerIndexHelper.estimateTemporalConvexCandidateCount(
                            graph, indexedClass, c.getKey(), conv, pred.getValue(), q);
                    if (est >= 0 && (best == null || est < best.estimatedCandidates)) {
                        best = new TemporalProbePlan(c.getKey(), null, q, conv, pred.getValue(), est);
                    }
                }
            } else if (TinkerIndexHelper.canQueryTemporally(graph, indexedClass, pred.getBiPredicate())) {
                final Temporal.Quantifier q = pred instanceof TemporalP
                        ? ((TemporalP) pred).getQuantifier() : Temporal.Quantifier.ALL;
                final int est = TinkerIndexHelper.estimateTemporalCandidateCount(
                        graph, indexedClass, c.getKey(), pred.getBiPredicate(), pred.getValue(), q);
                final int effectiveEst = est >= 0 ? est : Integer.MAX_VALUE - 1;
                if (best == null || effectiveEst < best.estimatedCandidates) {
                    best = new TemporalProbePlan(c.getKey(), (Temporal) pred.getBiPredicate(), q, null, pred.getValue(), effectiveEst);
                }
            }
        }

        // 2. Folded AllenFilterSteps (requires temporalIndexEnabled)
        if (this.temporalIndexEnabled && indexedKeys.contains(Lifetime.TEMPORAL_INTERVALS)) {
            for (final AllenFilterStep step : this.allenFilterSteps) {
                if (TinkerIndexHelper.canQueryTemporally(graph, indexedClass, step.getRelation())) {
                    final Lifetime target = step.getTargetLifetime(graph);
                    final Temporal.Quantifier q = step.getQuantifier();
                    final int est = TinkerIndexHelper.estimateTemporalCandidateCount(
                            graph, indexedClass, Lifetime.TEMPORAL_INTERVALS, step.getRelation(), target, q);
                    final int effectiveEst = est >= 0 ? est : Integer.MAX_VALUE - 1;
                    if (best == null || effectiveEst < best.estimatedCandidates) {
                        best = new TemporalProbePlan(Lifetime.TEMPORAL_INTERVALS, step.getRelation(), q, null, target, effectiveEst);
                    }
                }
            }

            // 3. Leading AtTimeStep / WindowStep
            if (nextViewWindow != null && TinkerIndexHelper.canQueryTemporally(graph, indexedClass, Temporal.intersects)) {
                final int est = TinkerIndexHelper.estimateTemporalCandidateCount(
                        graph, indexedClass, Lifetime.TEMPORAL_INTERVALS, Temporal.intersects, nextViewWindow, Temporal.Quantifier.ANY);
                final int effectiveEst = est >= 0 ? est : Integer.MAX_VALUE - 1;
                if (best == null || effectiveEst < best.estimatedCandidates) {
                    best = new TemporalProbePlan(Lifetime.TEMPORAL_INTERVALS, Temporal.intersects, Temporal.Quantifier.ANY, null, nextViewWindow, effectiveEst);
                }
            }
        }

        if (best == null) {
            return null;
        }

        if (this.temporalCostBased && best.estimatedCandidates < Integer.MAX_VALUE - 1) {
            final int totalElements = Vertex.class.isAssignableFrom(indexedClass)
                    ? graph.getVerticesCount() : graph.getEdgesCount();
            if (totalElements > 0) {
                final int indexedIntervals = TinkerIndexHelper.getTemporalIndexedIntervalCount(
                        graph, indexedClass, best.key);
                final int indexedElements = TinkerIndexHelper.getTemporalIndexedElementCount(
                        graph, indexedClass, best.key);
                final int treeEntries = indexedIntervals > 0 ? indexedIntervals : totalElements;
                final double meanMultiplicity = (indexedIntervals > 0 && indexedElements > 0)
                        ? (double) indexedIntervals / indexedElements : 1.0d;
                final double effectiveRatio = computeEffectiveCostRatio(
                        this.temporalCostRatio, this.temporalIntervalCost, treeEntries, meanMultiplicity);
                if (best.estimatedCandidates * effectiveRatio >= totalElements) {
                    return null;
                }
            }
        }

        return best;
    }

    /**
     * Effective cost of one candidate interval entry returned by an index probe, relative to evaluating one
     * element in a sequential scan: {@code c_iv + c_step * log2(max(M, 2)) / k}. Each visited interval entry
     * costs {@code c_iv} (in-order tree visit and bound check); each distinct candidate element (about
     * {@code R_cand / k} of them, with {@code k = M / N_idx} the mean interval multiplicity) additionally costs
     * {@code c_step * log2(M)} for random access, de-duplication, and exact post-filtering, where the
     * {@code log2(M)} factor tracks how probe locality degrades as the tree grows. No cache-size thresholds
     * are involved.
     */
    public static double computeEffectiveCostRatio(final double stepCost, final double intervalCost,
                                                   final int totalIndexedIntervals, final double meanMultiplicity) {
        final int effectiveM = Math.max(totalIndexedIntervals, 2);
        final double k = Math.max(1.0d, meanMultiplicity);
        return intervalCost + stepCost * (Math.log(effectiveM) / Math.log(2.0d)) / k;
    }

    private Lifetime findNextTemporalViewWindow() {
        Step<?, ?> next = this.getNextStep();
        while (next instanceof NoOpBarrierStep) {
            next = next.getNextStep();
        }
        if (next instanceof AtTimeStep) {
            final AtTimeStep<?> atStep = (AtTimeStep<?>) next;
            atStep.setPreFilteredByGraphStep(true);
            return atStep.getPointWindow();
        }
        if (next instanceof WindowStep) {
            final WindowStep<?> winStep = (WindowStep<?>) next;
            winStep.setPreFilteredByGraphStep(true);
            return winStep.getWindow();
        }
        return null;
    }

    private Lifetime getIndexedTemporalViewWindow(final AbstractTinkerGraph graph,
                                                  final Class<? extends Element> indexedClass,
                                                  final Lifetime nextViewWindow) {
        if (nextViewWindow == null || !this.temporalIndexEnabled) {
            return null;
        }
        if (!graph.getIndexedKeys(indexedClass).contains(Lifetime.TEMPORAL_INTERVALS)) {
            return null;
        }
        if (!TinkerIndexHelper.canQueryTemporally(graph, indexedClass, Temporal.intersects)) {
            return null;
        }
        return nextViewWindow;
    }

    private void recordTransactionalTemporalFilters(final AbstractTinkerGraph graph,
                                                    final Class<? extends Element> elementClass,
                                                    final Lifetime nextViewWindow) {
        if (!graph.features().graph().supportsTransactions()) {
            return;
        }
        if (nextViewWindow != null) {
            TinkerIndexHelper.recordTemporalAllenRead(graph, elementClass, Temporal.intersects, nextViewWindow);
        }
        for (final AllenFilterStep step : this.allenFilterSteps) {
            TinkerIndexHelper.recordTemporalAllenRead(graph, elementClass, step.getRelation(), step.getTargetLifetime(graph));
        }
        for (final HasContainer hc : this.hasContainers) {
            recordPredicateTemporalReads(graph, elementClass, hc.getKey(), hc.getPredicate());
        }
    }

    private static void recordPredicateTemporalReads(final AbstractTinkerGraph graph,
                                                     final Class<? extends Element> elementClass,
                                                     final String key,
                                                     final P<?> predicate) {
        if (predicate instanceof TemporalP) {
            TinkerIndexHelper.recordTemporalHasRead(graph, elementClass, key, (TemporalP) predicate);
        } else if (predicate instanceof ConnectiveP) {
            for (final P<?> child : ((ConnectiveP<?>) predicate).getPredicates()) {
                recordPredicateTemporalReads(graph, elementClass, key, child);
            }
        }
    }

    private HasContainer getIndexKey(final Class<? extends Element> indexedClass) {
        final AbstractTinkerGraph graph = (AbstractTinkerGraph) this.getTraversal().getGraph().get();
        final Set<String> indexedKeys = graph.getIndexedKeys(indexedClass);

        final Iterator<HasContainer> itty = IteratorUtils.filter(hasContainers.iterator(),
                c -> (c.getPredicate().getBiPredicate() == Compare.eq ||
                        (!(c.getPredicate() instanceof org.apache.tinkerpop.gremlin.process.traversal.TemporalP
                                && ((org.apache.tinkerpop.gremlin.process.traversal.TemporalP) c.getPredicate()).isNegated())
                                && TinkerIndexHelper.canQueryTemporally(graph, indexedClass, c.getPredicate().getBiPredicate()))) &&
                        indexedKeys.contains(c.getKey()));
        return itty.hasNext() ? itty.next() : null;
    }

    public AllenFilterStep getIndexAllenStep(final Class<? extends Element> indexedClass) {
        if (!this.temporalIndexEnabled) return null;
        final AbstractTinkerGraph graph = (AbstractTinkerGraph) this.getTraversal().getGraph().get();
        final Set<String> indexedKeys = graph.getIndexedKeys(indexedClass);
        if (!indexedKeys.contains(Lifetime.TEMPORAL_INTERVALS)) return null;

        for (final AllenFilterStep step : this.allenFilterSteps) {
            if (TinkerIndexHelper.canQueryTemporally(graph, indexedClass, step.getRelation())) {
                return step;
            }
        }
        return null;
    }

    @Override
    public String toString() {
        if (this.hasContainers.isEmpty() && this.allenFilterSteps.isEmpty())
            return super.toString();
        else {
            final List<Object> filters = new ArrayList<>(this.hasContainers);
            filters.addAll(this.allenFilterSteps);
            return (null == this.ids || 0 == this.ids.length) ?
                    StringFactory.stepString(this, this.returnClass.getSimpleName().toLowerCase(), filters) :
                    StringFactory.stepString(this, this.returnClass.getSimpleName().toLowerCase(), Arrays.toString(this.ids), filters);
        }
    }

    private boolean canStreamLazily() {
        final AbstractTinkerGraph graph = (AbstractTinkerGraph) this.getTraversal().getGraph().get();
        if (graph.features().graph().supportsTransactions()) {
            return false;
        }
        final org.apache.tinkerpop.gremlin.process.traversal.Traversal.Admin<?, ?> root =
                TraversalHelper.getRootTraversal(this.getTraversal());
        if (TraversalHelper.hasStepOfAssignableClassRecursively(Mutating.class, root)) {
            return false;
        }
        return !TraversalHelper.hasStepOfAssignableClassRecursively(
                org.apache.tinkerpop.gremlin.process.traversal.step.LambdaHolder.class, root);
    }

    private <E extends Element> Iterator<E> iteratorList(final Iterator<E> iterator, final Lifetime nextViewWindow) {
        final int allenSize = this.allenFilterSteps.size();
        final boolean hasHas = !this.hasContainers.isEmpty();
        final boolean lazyStream = canStreamLazily();

        // Hoist loop-invariant graph and target Lifetimes out of the full-scan loop.
        Temporal singleRel = null;
        Lifetime singleTarget = null;
        Temporal.Quantifier singleQuant = null;
        Temporal[] multiRels = null;
        Lifetime[] multiTargets = null;
        Temporal.Quantifier[] multiQuants = null;

        if (allenSize > 0) {
            final Graph g = Temporal.resolveGraph(this.getTraversal());
            if (allenSize == 1) {
                final AllenFilterStep step0 = this.allenFilterSteps.get(0);
                singleTarget = step0.getTargetLifetime(g);
                if (singleTarget == null || singleTarget.isEmpty()) {
                    CloseableIterator.closeIterator(iterator);
                    return Collections.emptyIterator();
                }
                singleRel = step0.getRelation();
                singleQuant = step0.getQuantifier();
            } else {
                multiRels = new Temporal[allenSize];
                multiTargets = new Lifetime[allenSize];
                multiQuants = new Temporal.Quantifier[allenSize];
                for (int i = 0; i < allenSize; i++) {
                    final AllenFilterStep step = this.allenFilterSteps.get(i);
                    final Lifetime tgt = step.getTargetLifetime(g);
                    if (tgt == null || tgt.isEmpty()) {
                        CloseableIterator.closeIterator(iterator);
                        return Collections.emptyIterator();
                    }
                    multiRels[i] = step.getRelation();
                    multiTargets[i] = tgt;
                    multiQuants[i] = step.getQuantifier();
                }
            }
        }

        if (lazyStream) {
            final Temporal fSingleRel = singleRel;
            final Lifetime fSingleTarget = singleTarget;
            final Temporal.Quantifier fSingleQuant = singleQuant;
            final Temporal[] fMultiRels = multiRels;
            final Lifetime[] fMultiTargets = multiTargets;
            final Temporal.Quantifier[] fMultiQuants = multiQuants;
            return new TinkerGraphIterator<>(new CloseableIterator<E>() {
                private E nextElem;
                private boolean prepared = false;
                private boolean closed = false;

                private void advance() {
                    nextElem = null;
                    if (!closed) {
                        while (iterator.hasNext()) {
                            final E e = iterator.next();
                            if (e == null) continue;
                            if (matchesScanFilters(e, hasHas, allenSize, fSingleRel, fSingleTarget, fSingleQuant,
                                    fMultiRels, fMultiTargets, fMultiQuants, nextViewWindow)) {
                                nextElem = e;
                                break;
                            }
                        }
                        if (nextElem == null) {
                            close();
                        }
                    }
                    prepared = true;
                }

                @Override
                public boolean hasNext() {
                    if (!prepared) advance();
                    return nextElem != null;
                }

                @Override
                public E next() {
                    if (!prepared) advance();
                    if (nextElem == null) throw new java.util.NoSuchElementException();
                    final E res = nextElem;
                    prepared = false;
                    return res;
                }

                @Override
                public void close() {
                    if (!closed) {
                        closed = true;
                        CloseableIterator.closeIterator(iterator);
                    }
                }
            });
        }

        final List<E> list = new ArrayList<>();
        try {
            while (iterator.hasNext()) {
                final E e = iterator.next();
                if (e == null)
                    continue;
                if (matchesScanFilters(e, hasHas, allenSize, singleRel, singleTarget, singleQuant,
                        multiRels, multiTargets, multiQuants, nextViewWindow)) {
                    list.add(e);
                }
            }
        } finally {
            // close the old iterator to release resources since we are returning a new iterator (over list)
            // out of this function.
            CloseableIterator.closeIterator(iterator);
        }

        return new TinkerGraphIterator<>(list.iterator());
    }

    private <E extends Element> boolean matchesScanFilters(final E e,
                                                           final boolean hasHas,
                                                           final int allenSize,
                                                           final Temporal singleRel,
                                                           final Lifetime singleTarget,
                                                           final Temporal.Quantifier singleQuant,
                                                           final Temporal[] multiRels,
                                                           final Lifetime[] multiTargets,
                                                           final Temporal.Quantifier[] multiQuants,
                                                           final Lifetime nextViewWindow) {
        try {
            if (hasHas && !HasContainer.testAll(e, this.hasContainers))
                return false;
            if (nextViewWindow != null && !LifetimeHelper.isElementAlive(e, nextViewWindow))
                return false;
            if (allenSize == 1) {
                final Lifetime srcLt = Lifetime.getLifetimeFromProperties(e);
                if (srcLt == null || srcLt.isEmpty() || !singleRel.test(srcLt, singleTarget, singleQuant))
                    return false;
            } else if (allenSize > 1) {
                final Lifetime srcLt = Lifetime.getLifetimeFromProperties(e);
                if (srcLt == null || srcLt.isEmpty())
                    return false;
                for (int i = 0; i < allenSize; i++) {
                    if (!multiRels[i].test(srcLt, multiTargets[i], multiQuants[i])) {
                        return false;
                    }
                }
            }
            return true;
        } catch (GremlinTypeErrorException ex) {
            if (getTraversal().isRoot() || !(getTraversal().getParent() instanceof FilterStep)) {
                return false;
            } else {
                throw ex;
            }
        }
    }

    @Override
    public List<HasContainer> getHasContainers() {
        return Collections.unmodifiableList(this.hasContainers);
    }

    @Override
    public void addHasContainer(final HasContainer hasContainer) {
        if (hasContainer.getPredicate() instanceof AndP) {
            for (final P<?> predicate : ((AndP<?>) hasContainer.getPredicate()).getPredicates()) {
                this.addHasContainer(new HasContainer(hasContainer.getKey(), predicate));
            }
        } else
            this.hasContainers.add(hasContainer);
    }

    @Override
    public TinkerGraphStep<S, E> clone() {
        final TinkerGraphStep<S, E> clone = (TinkerGraphStep<S, E>) super.clone();
        clone.hasContainers = new ArrayList<>(this.hasContainers.size());
        for (final HasContainer hc : this.hasContainers) {
            clone.hasContainers.add(hc.clone());
        }
        clone.temporalIndexEnabled = this.temporalIndexEnabled;
        clone.temporalCostBased = this.temporalCostBased;
        clone.temporalCostRatio = this.temporalCostRatio;
        clone.lastExecutionUsedTemporalIndex = false;
        clone.iterators = new ArrayList<>();
        clone.setIteratorSupplier(() -> (Iterator<E>) (Vertex.class.isAssignableFrom(clone.returnClass) ? clone.vertices() : clone.edges()));
        return clone;
    }

    @Override
    public int hashCode() {
        return super.hashCode() ^ this.hasContainers.hashCode();
    }

    @Override
    public void close() {
        iterators.forEach(CloseableIterator::closeIterator);
    }
}
