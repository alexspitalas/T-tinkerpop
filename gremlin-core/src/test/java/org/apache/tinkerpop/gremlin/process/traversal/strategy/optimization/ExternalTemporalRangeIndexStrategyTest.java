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

import org.apache.tinkerpop.gremlin.process.traversal.Temporal;
import org.apache.tinkerpop.gremlin.process.traversal.TemporalP;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategies;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.AllenFilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversalStrategies;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalHelper;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;
import org.apache.tinkerpop.gremlin.structure.util.empty.EmptyGraph;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ExternalTemporalRangeIndexStrategyTest {

    @Test
    public void shouldInjectBoundingBoxPreFilterForDuringAny() {
        final Lifetime ref = Lifetime.from(1_000L, 2_000L);
        final Traversal.Admin<?, ?> t = EmptyGraph.instance().traversal().E()
                .temporalDuring(ref).with(Temporal.ANY).asAdmin();
        applyStrategies(t);

        final List<HasStep> hasSteps = TraversalHelper.getStepsOfClass(HasStep.class, t);
        assertEquals(1, hasSteps.size());
        final List<HasContainer> containers = hasSteps.get(0).getHasContainers();
        assertEquals(2, containers.size());
        assertEquals(Lifetime.START_TIME, containers.get(0).getKey());
        assertEquals(Lifetime.END_TIME, containers.get(1).getKey());
        assertEquals(1, TraversalHelper.getStepsOfClass(AllenFilterStep.class, t).size());
    }

    @Test
    public void shouldSkipUnboundedMatchingIntersectsToPreserveOpenWorldSemantics() {
        final Lifetime ref = Lifetime.from(1_000L, 2_000L);
        final Traversal.Admin<?, ?> t = EmptyGraph.instance().traversal().E()
                .temporalIntersects(ref).asAdmin();
        applyStrategies(t);

        assertEquals(0, TraversalHelper.getStepsOfClass(HasStep.class, t).size());
    }

    @Test
    public void shouldComposeWithAlgebraicFusionToPushConvexBetweenPreFilter() {
        final Lifetime ref = Lifetime.from(1_000L, 2_000L);
        final Traversal.Admin<?, ?> t = EmptyGraph.instance().traversal().E().or(
                __.temporalBefore(ref).with(Temporal.ANY),
                __.temporalMeets(ref).with(Temporal.ANY),
                __.temporalOverlaps(ref).with(Temporal.ANY)
        ).asAdmin();
        applyStrategies(t);

        final List<HasStep> hasSteps = TraversalHelper.getStepsOfClass(HasStep.class, t);
        assertEquals(2, hasSteps.size());
        final List<HasContainer> firstContainers = hasSteps.get(0).getHasContainers();
        final List<HasContainer> secondContainers = hasSteps.get(1).getHasContainers();
        assertEquals(Lifetime.START_TIME, firstContainers.get(0).getKey());
        assertTrue(secondContainers.get(0).getPredicate() instanceof TemporalP);
    }

    @Test
    public void shouldSkipBoundingBoxPushdownWhenSpanExceedsMaxQuerySpanSafeguard() {
        final Lifetime narrow = Lifetime.from(1_000L, 1_500L);
        final Lifetime broad = Lifetime.from(1_000L, 100_000L);

        final TraversalStrategies guarded = new DefaultTraversalStrategies();
        guarded.addStrategies(
                TemporalAlgebraicOptimizationStrategy.instance(),
                ExternalTemporalRangeIndexStrategy.build().maxQuerySpanMillis(10_000L).create());

        final Traversal.Admin<?, ?> tNarrow = EmptyGraph.instance().traversal().E()
                .temporalDuring(narrow).with(Temporal.ANY).asAdmin();
        tNarrow.setStrategies(guarded);
        tNarrow.applyStrategies();
        assertEquals(1, TraversalHelper.getStepsOfClass(HasStep.class, tNarrow).size());

        final Traversal.Admin<?, ?> tBroad = EmptyGraph.instance().traversal().E()
                .temporalDuring(broad).with(Temporal.ANY).asAdmin();
        tBroad.setStrategies(guarded);
        tBroad.applyStrategies();
        assertEquals(0, TraversalHelper.getStepsOfClass(HasStep.class, tBroad).size());
    }

    @Test
    public void shouldSkipSkewedBurstAndHighCardinalityQueriesUsingSampledEstimator() {
        // 100K edges over [0, 100_000_000): 40% concentrated in a 1% skewed burst [50_000_000, 51_000_000),
        // remaining 60% spread uniformly across the full 100M ms domain.
        final SampledTemporalCardinalityEstimator estimator = new SampledTemporalCardinalityEstimator();
        for (int i = 0; i < 40_000; i++) {
            final long s = 50_000_000L + (i % 900_000L);
            estimator.observe(Edge.class, s, s + 10_000L);
        }
        for (int i = 0; i < 60_000; i++) {
            final long s = (i * 1_660L) % 99_900_000L;
            estimator.observe(Edge.class, s, s + 10_000L);
        }
        assertEquals(100_000L, estimator.getPopulationCount(Edge.class));
        assertEquals(SampledTemporalCardinalityEstimator.DEFAULT_CAPACITY, estimator.getSampleCount(Edge.class));

        final TraversalStrategies sampled = new DefaultTraversalStrategies();
        sampled.addStrategies(
                TemporalAlgebraicOptimizationStrategy.instance(),
                ExternalTemporalRangeIndexStrategy.build()
                        .cardinalityEstimator(estimator)
                        .maxEstimatedHits(10_000L)
                        .create());

        // 1. Quiet 1% window (~600 hits << 10K cutoff): must push down
        final Traversal.Admin<?, ?> tQuiet = EmptyGraph.instance().traversal().E()
                .temporalDuring(Lifetime.from(10_000_000L, 11_000_000L)).with(Temporal.ANY).asAdmin();
        tQuiet.setStrategies(sampled);
        tQuiet.applyStrategies();
        assertEquals("Quiet 1% window must push down", 1, TraversalHelper.getStepsOfClass(HasStep.class, tQuiet).size());

        // 2. Skewed 1% burst (~40K hits >> 10K cutoff): must skip pushdown despite narrow 1% duration!
        final Traversal.Admin<?, ?> tBurst = EmptyGraph.instance().traversal().E()
                .temporalDuring(Lifetime.from(50_000_000L, 51_000_000L)).with(Temporal.ANY).asAdmin();
        tBurst.setStrategies(sampled);
        tBurst.applyStrategies();
        assertEquals("Skewed 1% burst must skip pushdown", 0, TraversalHelper.getStepsOfClass(HasStep.class, tBurst).size());

        // 3. One-sided Before query matching ~70% of edges: must also skip pushdown
        final Traversal.Admin<?, ?> tBroadBefore = EmptyGraph.instance().traversal().E()
                .temporalBefore(Lifetime.from(60_000_000L, 61_000_000L)).asAdmin();
        tBroadBefore.setStrategies(sampled);
        tBroadBefore.applyStrategies();
        assertEquals("Broad one-sided before must skip pushdown", 0, TraversalHelper.getStepsOfClass(HasStep.class, tBroadBefore).size());

        // 4. Selective one-sided Before query (~1.2% of edges ~1,200 hits): must push down
        final Traversal.Admin<?, ?> tNarrowBefore = EmptyGraph.instance().traversal().E()
                .temporalBefore(Lifetime.from(2_000_000L, 3_000_000L)).asAdmin();
        tNarrowBefore.setStrategies(sampled);
        tNarrowBefore.applyStrategies();
        assertEquals("Selective one-sided before must push down", 1, TraversalHelper.getStepsOfClass(HasStep.class, tNarrowBefore).size());
    }

    private static void applyStrategies(final Traversal.Admin<?, ?> traversal) {
        final TraversalStrategies strategies = new DefaultTraversalStrategies();
        strategies.addStrategies(
                TemporalAlgebraicOptimizationStrategy.instance(),
                ExternalTemporalRangeIndexStrategy.build().create());
        traversal.setStrategies(strategies);
        traversal.applyStrategies();
    }
}
