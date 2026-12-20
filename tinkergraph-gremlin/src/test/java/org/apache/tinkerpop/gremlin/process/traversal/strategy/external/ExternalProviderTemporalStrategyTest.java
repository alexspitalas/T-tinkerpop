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
package org.apache.tinkerpop.gremlin.process.traversal.strategy.external;

import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Temporal;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.AllenFilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.PropertiesStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalHelper;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.PropertyType;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;
import org.apache.tinkerpop.gremlin.tinkergraph.process.traversal.step.sideEffect.TinkerGraphStep;
import org.apache.tinkerpop.gremlin.tinkergraph.process.traversal.strategy.optimization.TemporalIndexOptimizationStrategy;
import org.apache.tinkerpop.gremlin.tinkergraph.process.traversal.strategy.optimization.TinkerGraphStepStrategy;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerGraph;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Regression tests verifying storage-agnostic interoperability when an unmodified external TinkerPop provider
 * (such as JanusGraph) registers a {@link TraversalStrategy.ProviderOptimizationStrategy} that:
 * <ol>
 *   <li>Replaces {@link GraphStep} and {@link VertexStep} with provider subclasses that do not copy or evaluate
 *       folded {@link AllenFilterStep} predicates,</li>
 *   <li>Unwraps {@code WrappedVertex} ({@code TemporalVertex}) inside custom {@link VertexStep},
 *       {@link PropertiesStep}, and multi-query {@link HasStep} implementations, and</li>
 *   <li>Executes heterogeneous branching views ({@code union}, {@code optional}, {@code where}) with distinct
 *       per-branch temporal scopes.</li>
 * </ol>
 */
public class ExternalProviderTemporalStrategyTest {

    /** Simulates an unmodified provider GraphStep (like JanusGraphStep) that ignores GraphStep.allenFilterSteps. */
    private static final class MockExternalGraphStep<S, E extends Element> extends GraphStep<S, E> {
        MockExternalGraphStep(final GraphStep<S, E> orig) {
            super(orig.getTraversal(), orig.getReturnClass(), orig.isStartStep(), orig.getIds());
            orig.getLabels().forEach(this::addLabel);
        }
    }

    /** Simulates JanusGraphVertexStep: unwraps WrappedVertex and overrides flatMap without checking allenFilterSteps. */
    private static final class MockExternalVertexStep<E extends Element> extends VertexStep<E> {
        MockExternalVertexStep(final VertexStep<E> orig) {
            super(orig.getTraversal(), orig.getReturnClass(), orig.getDirection(), orig.getEdgeLabels());
            orig.getLabels().forEach(this::addLabel);
        }

        @Override
        @SuppressWarnings("unchecked")
        protected Iterator<E> flatMap(final Traverser.Admin<Vertex> traverser) {
            final Vertex raw = (Vertex) Lifetime.unwrapElement(traverser.get());
            return Vertex.class.isAssignableFrom(getReturnClass())
                    ? (Iterator<E>) raw.vertices(getDirection(), getEdgeLabels())
                    : (Iterator<E>) raw.edges(getDirection(), getEdgeLabels());
        }
    }

    /** Simulates JanusGraphPropertiesStep: unwraps WrappedVertex before reading properties directly from storage. */
    private static final class MockExternalPropertiesStep<E> extends PropertiesStep<E> {
        MockExternalPropertiesStep(final PropertiesStep<E> orig) {
            super(orig.getTraversal(), orig.getReturnType(), orig.getPropertyKeys());
            orig.getLabels().forEach(this::addLabel);
        }

        @Override
        @SuppressWarnings("unchecked")
        protected Iterator<E> flatMap(final Traverser.Admin<Element> traverser) {
            final Element raw = Lifetime.unwrapElement(traverser.get());
            return getReturnType() == PropertyType.VALUE
                    ? raw.values(getPropertyKeys())
                    : (Iterator<E>) raw.properties(getPropertyKeys());
        }
    }

    /** Simulates JanusGraphHasStep (useMultiQuery=true): unwraps WrappedVertex and evaluates raw properties. */
    private static final class MockExternalHasStep<S extends Element> extends HasStep<S> {
        MockExternalHasStep(final HasStep<S> orig) {
            super(orig.getTraversal(), orig.getHasContainers().toArray(new HasContainer[0]));
            orig.getLabels().forEach(this::addLabel);
        }

        @Override
        protected boolean filter(final Traverser.Admin<S> traverser) {
            final Element raw = Lifetime.unwrapElement(traverser.get());
            return HasContainer.testAll(raw, getHasContainers());
        }
    }

    private static final class MockExternalProviderStrategy
            extends AbstractTraversalStrategy<TraversalStrategy.ProviderOptimizationStrategy>
            implements TraversalStrategy.ProviderOptimizationStrategy {

        @Override
        @SuppressWarnings({"unchecked", "rawtypes"})
        public void apply(final Traversal.Admin<?, ?> traversal) {
            for (final GraphStep gs : TraversalHelper.getStepsOfClass(GraphStep.class, traversal)) {
                TraversalHelper.replaceStep((Step) gs, (Step) new MockExternalGraphStep<>(gs), traversal);
            }
            for (final VertexStep vs : TraversalHelper.getStepsOfClass(VertexStep.class, traversal)) {
                TraversalHelper.replaceStep((Step) vs, (Step) new MockExternalVertexStep<>(vs), traversal);
            }
            for (final PropertiesStep ps : TraversalHelper.getStepsOfClass(PropertiesStep.class, traversal)) {
                TraversalHelper.replaceStep((Step) ps, (Step) new MockExternalPropertiesStep<>(ps), traversal);
            }
            for (final HasStep hs : TraversalHelper.getStepsOfClass(HasStep.class, traversal)) {
                TraversalHelper.replaceStep((Step) hs, (Step) new MockExternalHasStep<>(hs), traversal);
            }
        }
    }

    @Test
    public void shouldPreserveAllenFiltersAndRewriteTemporalViewsForExternalProviders() {
        final TinkerGraph graph = TinkerGraph.open();
        final GraphTraversalSource baseG = graph.traversal();
        final Vertex alice = baseG.addV("person").property("name", "alice")
                .lifetime(1000L, 5000L)
                .lifetimeProperty("role", "engineer", 1500L, 3500L)
                .next();
        final Vertex bob = baseG.addV("person").property("name", "bob")
                .lifetime(1000L, 5000L)
                .lifetimeProperty("role", "lead", 1200L, 2200L)
                .next();
        baseG.addE("knows").from(alice).to(bob).lifetime(1200L, 2000L).iterate();
        baseG.addE("knows").from(alice).to(bob).lifetime(3000L, 4000L).iterate();

        final GraphTraversalSource g = graph.traversal()
                .withoutStrategies(TinkerGraphStepStrategy.class)
                .withStrategies(new MockExternalProviderStrategy());

        // 1. TemporalGraphStepStrategy must NOT fold AllenFilterStep into MockExternalGraphStep or MockExternalVertexStep
        final Lifetime ref = Lifetime.from(2500L, 2800L);
        final GraphTraversal<Edge, Edge> edgeQuery = g.E().temporalBefore(ref).with(Temporal.ANY);
        edgeQuery.asAdmin().applyStrategies();
        assertTrue("AllenFilterStep must remain in pipeline for unmodified external GraphStep",
                TraversalHelper.hasStepOfClass(AllenFilterStep.class, edgeQuery.asAdmin()));
        assertEquals(1, edgeQuery.toList().size());

        final GraphTraversal<Vertex, Edge> outEQuery = g.V(alice).outE("knows").temporalBefore(ref).with(Temporal.ANY);
        outEQuery.asAdmin().applyStrategies();
        assertTrue("AllenFilterStep must remain in pipeline for unmodified external VertexStep",
                TraversalHelper.hasStepOfClass(AllenFilterStep.class, outEQuery.asAdmin()));
        assertEquals(1, outEQuery.toList().size());

        // 2. TemporalGraphViewStrategy must rewrite window()/atTime() navigation, properties, and has() so
        //    provider steps that unwrap WrappedVertex cannot bypass temporal filtering.
        final List<Object> friendAt1500 = g.V(alice).atTime(1500L).out("knows").values("name").toList();
        final List<Object> friendAt2500 = g.V(alice).atTime(2500L).out("knows").values("name").toList();
        assertEquals(Collections.singletonList("bob"), friendAt1500);
        assertTrue("Edge is not alive at t=2500", friendAt2500.isEmpty());

        final long windowedOutCount = g.V().window(1000L, 2500L).out("knows").count().next();
        assertEquals(1L, windowedOutCount);

        final List<Object> roleAt2000 = g.V(alice).atTime(2000L).values("role").toList();
        final List<Object> roleAt4500 = g.V(alice).atTime(4500L).values("role").toList();
        assertEquals(Collections.singletonList("engineer"), roleAt2000);
        assertTrue("Role property expired at t=3500", roleAt4500.isEmpty());

        // 3. Multi-query HasStep unwrapping must NOT bypass VertexProperty lifetimes under atTime/window
        assertEquals(Collections.singletonList(alice), g.V().atTime(2000L).has("role", "engineer").toList());
        assertEquals(Collections.emptyList(), g.V().atTime(4500L).has("role", "engineer").toList());
        assertEquals(Collections.singletonList("bob"),
                g.V(alice).atTime(1500L).out("knows").has("role", "lead").values("name").toList());
        assertEquals(Collections.emptyList(),
                g.V(alice).atTime(3200L).out("knows").has("role", "lead").values("name").toList());

        // 4. Path/simplePath parity: external-provider rewrite must NOT leak intermediate Edge/VertexProperty into Path
        final List<Object> extOutPath = g.V(alice).atTime(1500L).out("knows").path().next().objects();
        final List<Object> baseOutPath = baseG.V(alice).atTime(1500L).out("knows").path().next().objects();
        assertEquals(2, extOutPath.size());
        assertEquals(Arrays.asList(alice, bob), extOutPath);
        assertEquals(baseOutPath, extOutPath);

        final List<Object> extValPath = g.V(alice).atTime(2000L).values("role").path().next().objects();
        final List<Object> baseValPath = baseG.V(alice).atTime(2000L).values("role").path().next().objects();
        assertEquals(2, extValPath.size());
        assertEquals(Arrays.asList(alice, "engineer"), extValPath);
        assertEquals(baseValPath, extValPath);

        assertEquals(
                baseG.V(alice).window(1000L, 4500L).out("knows").simplePath().count().next(),
                g.V(alice).window(1000L, 4500L).out("knows").simplePath().count().next());
    }

    @Test
    public void shouldPreservePerBranchDynamicScopesAcrossUnionOptionalAndWhereOnExternalProviders() {
        final TinkerGraph graph = TinkerGraph.open();
        final GraphTraversalSource baseG = graph.traversal();
        final Vertex a = baseG.addV("person").property("name", "a").lifetime(0L, 1000L).next();
        final Vertex b = baseG.addV("person").property("name", "b").lifetime(0L, 1000L).next();
        final Vertex c = baseG.addV("person").property("name", "c").lifetime(0L, 1000L).next();
        final Vertex d = baseG.addV("person").property("name", "d").lifetime(0L, 1000L).next();
        baseG.addE("contact").from(a).to(b).lifetime(100L, 200L).iterate();
        baseG.addE("contact").from(b).to(c).lifetime(500L, 600L).iterate();
        baseG.addE("contact").from(a).to(d).lifetime(700L, 800L).iterate();

        final GraphTraversalSource g = graph.traversal()
                .withoutStrategies(TinkerGraphStepStrategy.class)
                .withStrategies(new MockExternalProviderStrategy());

        // Disjoint branch windows must NOT bleed into each other across hops
        final List<Object> twoHop = g.V(a)
                .<Vertex>union(__.<Vertex>window(100L, 200L), __.<Vertex>window(500L, 600L))
                .out("contact").out("contact").values("name").toList();
        assertEquals("Branch [100,200) must not cross [500,600) at hop 2", Collections.emptyList(), twoHop);

        // Mixed scoped + unscoped union branches must each preserve their own scope
        final List<Object> mixedUnion = g.V(a)
                .<Vertex>union(__.<Vertex>window(100L, 200L), __.<Vertex>identity())
                .out("contact").values("name").toList();
        Collections.sort(mixedUnion, (x, y) -> String.valueOf(x).compareTo(String.valueOf(y)));
        assertEquals(Arrays.asList("b", "b", "d"), mixedUnion);

        // optional(window(...)) must preserve temporal scope when the branch matches
        final List<Object> optScoped = g.V(a).optional(__.<Vertex>window(100L, 200L))
                .out("contact").values("name").toList();
        assertEquals(Collections.singletonList("b"), optScoped);

        // where(...) child traversal must inherit active temporal scope
        final List<Object> whereMatch = g.V(a).window(100L, 250L)
                .where(__.out("contact").has("name", "b")).values("name").toList();
        final List<Object> whereNoMatch = g.V(a).window(100L, 250L)
                .where(__.out("contact").has("name", "d")).values("name").toList();
        assertEquals(Collections.singletonList("a"), whereMatch);
        assertEquals(Collections.emptyList(), whereNoMatch);
    }

    @Test
    public void shouldFoldConsecutiveAllenFiltersIntoTinkerGraphStepEvenWithoutTemporalIndexStrategy() {
        final TinkerGraph graph = TinkerGraph.open();
        final GraphTraversalSource g = graph.traversal()
                .withoutStrategies(TemporalIndexOptimizationStrategy.class);
        final Vertex a = g.addV("n").next();
        final Vertex b = g.addV("n").next();
        g.addE("flight").from(a).to(b).lifetime(100L, 200L).iterate();
        g.addE("flight").from(a).to(b).lifetime(300L, 400L).iterate();
        g.addE("flight").from(a).to(b).lifetime(500L, 600L).iterate();

        final GraphTraversal<Edge, Edge> t = g.E()
                .temporalAfter(Lifetime.from(200L, 250L))
                .temporalBefore(Lifetime.from(450L, 480L));
        t.asAdmin().applyStrategies();

        assertFalse("Consecutive AllenFilterSteps must be folded into TinkerGraphStep",
                TraversalHelper.hasStepOfClass(AllenFilterStep.class, t.asAdmin()));
        final TinkerGraphStep<?, ?> startStep = (TinkerGraphStep<?, ?>) t.asAdmin().getStartStep();
        assertEquals(2, startStep.getAllenFilterSteps().size());
        assertEquals(1, t.toList().size());
    }

    @Test
    public void shouldIntersectNestedOverlappingWindowsBeforeUnwrappingOnExternalProviders() {
        final TinkerGraph graph = TinkerGraph.open();
        final GraphTraversalSource baseG = graph.traversal();
        // Vertex u is alive during [100,150) U [550,600): overlaps [100,500) and [200,600) individually,
        // but is DEAD during their intersection [200,500).
        final Vertex u = baseG.addV("person").property("name", "u")
                .lifetime(100L, 150L).addInterval(550L, 600L).next();
        // Vertex u2 is alive during [250,450): alive inside the intersection [200,500).
        final Vertex u2 = baseG.addV("person").property("name", "u2")
                .lifetime(250L, 450L).next();
        final Vertex target = baseG.addV("person").property("name", "target")
                .lifetime(0L, 1000L).next();
        baseG.addE("e").from(u).to(target).lifetime(100L, 150L).addInterval(550L, 600L).iterate();
        baseG.addE("e").from(u2).to(target).lifetime(250L, 450L).iterate();

        final GraphTraversalSource g = graph.traversal()
                .withoutStrategies(TinkerGraphStepStrategy.class)
                .withStrategies(new MockExternalProviderStrategy());

        // Overlapping nested windows -> effective window [200,500), must match only u2 -> target
        assertEquals(
                baseG.V().window(100L, 500L).window(200L, 600L).out("e").count().next(),
                g.V().window(100L, 500L).window(200L, 600L).out("e").count().next());
        assertEquals(Long.valueOf(1L),
                g.V().window(100L, 500L).window(200L, 600L).out("e").count().next());
        assertEquals(
                baseG.V().window(100L, 500L).window(200L, 600L).outE("e").count().next(),
                g.V().window(100L, 500L).window(200L, 600L).outE("e").count().next());

        // Disjoint nested windows -> empty effective window, must return 0
        assertEquals(
                baseG.V().window(100L, 200L).window(300L, 400L).out("e").count().next(),
                g.V().window(100L, 200L).window(300L, 400L).out("e").count().next());
        assertEquals(Long.valueOf(0L),
                g.V().window(100L, 200L).window(300L, 400L).out("e").count().next());
    }
}
