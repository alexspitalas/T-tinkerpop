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
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.AllenFilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.AtTimeStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.FilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.WindowStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.NoOpBarrierStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer;
import org.apache.tinkerpop.gremlin.process.traversal.util.AndP;
import org.apache.tinkerpop.gremlin.process.traversal.util.ConnectiveP;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;
import org.apache.tinkerpop.gremlin.structure.util.CloseableIterator;
import org.apache.tinkerpop.gremlin.structure.util.StringFactory;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.AbstractTinkerGraph;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TemporalTinkerIndex;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerGraphIterator;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerIndexHelper;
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
    /**
     * List of iterators opened by this step.
     */
    private List<Iterator> iterators = new ArrayList<>();

    public void enableTemporalIndex() {
        this.temporalIndexEnabled = true;
    }

    public boolean isTemporalIndexEnabled() {
        return this.temporalIndexEnabled;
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

    private Iterator<? extends Edge> edges() {
        final AbstractTinkerGraph graph = (AbstractTinkerGraph) this.getTraversal().getGraph().get();
        final Lifetime nextViewWindow = findNextTemporalViewWindow();
        recordTransactionalTemporalFilters(graph, Edge.class, nextViewWindow);
        final HasContainer indexedContainer = getIndexKey(Edge.class);
        final AllenFilterStep indexedAllenStep = indexedContainer == null ? getIndexAllenStep(Edge.class) : null;
        final Lifetime indexedViewWindow = (indexedContainer == null && indexedAllenStep == null)
                ? getIndexedTemporalViewWindow(graph, Edge.class, nextViewWindow) : null;
        Iterator<? extends Edge> iterator;
        // ids are present, filter on them first
        if (null == this.ids)
            iterator = Collections.emptyIterator();
        else if (this.ids.length > 0)
            iterator = this.iteratorList(graph.edges(this.ids));
        else if (null != indexedContainer)
            iterator = this.iteratorList((Iterator<Edge>) (Iterator) TinkerIndexHelper.queryEdgeIndex(graph, indexedContainer.getKey(), indexedContainer.getPredicate().getBiPredicate(), indexedContainer.getPredicate().getValue()).iterator());
        else if (null != indexedAllenStep)
            iterator = this.iteratorList((Iterator<Edge>) (Iterator) TinkerIndexHelper.queryEdgeIndex(graph, Lifetime.TEMPORAL_INTERVALS, indexedAllenStep.getRelation(), indexedAllenStep.getReferenceTarget()).iterator());
        else if (null != indexedViewWindow)
            iterator = this.iteratorList((Iterator<Edge>) (Iterator) TinkerIndexHelper.queryEdgeIndex(graph, Lifetime.TEMPORAL_INTERVALS, Temporal.intersects, indexedViewWindow).iterator());
        else
            iterator = this.iteratorList(graph.edges());

        iterators.add(iterator);

        return iterator;
    }

    private Iterator<? extends Vertex> vertices() {
        final AbstractTinkerGraph graph = (AbstractTinkerGraph) this.getTraversal().getGraph().get();
        final Lifetime nextViewWindow = findNextTemporalViewWindow();
        recordTransactionalTemporalFilters(graph, Vertex.class, nextViewWindow);
        final HasContainer indexedContainer = getIndexKey(Vertex.class);
        final AllenFilterStep indexedAllenStep = indexedContainer == null ? getIndexAllenStep(Vertex.class) : null;
        final Lifetime indexedViewWindow = (indexedContainer == null && indexedAllenStep == null)
                ? getIndexedTemporalViewWindow(graph, Vertex.class, nextViewWindow) : null;
        Iterator<? extends Vertex> iterator;
        // ids are present, filter on them first
        if (null == this.ids)
            iterator = Collections.emptyIterator();
        else if (this.ids.length > 0)
            iterator = this.iteratorList(graph.vertices(this.ids));
        else if (null != indexedContainer)
            iterator = this.iteratorList((Iterator<Vertex>) (Iterator) TinkerIndexHelper.queryVertexIndex(graph, indexedContainer.getKey(), indexedContainer.getPredicate().getBiPredicate(), indexedContainer.getPredicate().getValue()).iterator());
        else if (null != indexedAllenStep)
            iterator = this.iteratorList((Iterator<Vertex>) (Iterator) TinkerIndexHelper.queryVertexIndex(graph, Lifetime.TEMPORAL_INTERVALS, indexedAllenStep.getRelation(), indexedAllenStep.getReferenceTarget()).iterator());
        else if (null != indexedViewWindow)
            iterator = this.iteratorList((Iterator<Vertex>) (Iterator) TinkerIndexHelper.queryVertexIndex(graph, Lifetime.TEMPORAL_INTERVALS, Temporal.intersects, indexedViewWindow).iterator());
        else
            iterator = this.iteratorList(graph.vertices());

        iterators.add(iterator);

        return iterator;
    }

    private Lifetime findNextTemporalViewWindow() {
        Step<?, ?> next = this.getNextStep();
        while (next instanceof NoOpBarrierStep) {
            next = next.getNextStep();
        }
        if (next instanceof AtTimeStep) {
            final java.util.Date instant = ((AtTimeStep<?>) next).getInstant();
            return Lifetime.from(instant, instant);
        }
        if (next instanceof WindowStep) {
            return ((WindowStep<?>) next).getWindow();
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
            TinkerIndexHelper.recordTemporalAllenRead(graph, elementClass, step.getRelation(), step.getReferenceTarget());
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

    private <E extends Element> Iterator<E> iteratorList(final Iterator<E> iterator) {
        final List<E> list = new ArrayList<>();

        try {
            while (iterator.hasNext()) {
                final E e = iterator.next();
                try {
                    if (HasContainer.testAll(e, this.hasContainers) && testAllAllen(e, this.allenFilterSteps))
                        list.add(e);
                } catch (GremlinTypeErrorException ex) {
                    if (getTraversal().isRoot() || !(getTraversal().getParent() instanceof FilterStep)) {
                        /*
                         * Either we are at the top level of the query, or our parent query is not a FilterStep and thus
                         * cannot handle a GremlinTypeErrorException. In any of these cases we do a binary reduction
                         * from ERROR -> FALSE and filter the solution quietly.
                         */
                    } else {
                        // not a ternary -> binary reducer, pass the ERROR on
                        throw ex;
                    }
                }
            }
        } finally {
            // close the old iterator to release resources since we are returning a new iterator (over list)
            // out of this function.
            CloseableIterator.closeIterator(iterator);
        }

        return new TinkerGraphIterator<>(list.iterator());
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
