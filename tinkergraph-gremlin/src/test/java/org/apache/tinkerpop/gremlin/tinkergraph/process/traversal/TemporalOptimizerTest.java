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
package org.apache.tinkerpop.gremlin.tinkergraph.process.traversal;

import org.apache.tinkerpop.gremlin.process.traversal.Temporal;
import org.apache.tinkerpop.gremlin.process.traversal.TemporalP;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.NoneStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.OrStep;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.optimization.TemporalAlgebraicOptimizationStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalHelper;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;
import org.apache.tinkerpop.gremlin.tinkergraph.process.traversal.step.sideEffect.TinkerGraphStep;
import org.apache.tinkerpop.gremlin.tinkergraph.process.traversal.strategy.optimization.TemporalIndexOptimizationStrategy;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.IntervalTree;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerGraph;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerTransactionGraph;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Exhaustive unit and integration verification for:
 * 1. Exact O(log M) order-statistic cardinality estimation in {@link IntervalTree};
 * 2. Cost-based index vs. scan routing and convex {@code TemporalP.between} probing in {@link TinkerGraphStep};
 * 3. Provably sound disjunctive convex fusion, conjunctive intersection, quantifier guards, and compile-time
 *    unsatisfiability pruning in {@link TemporalAlgebraicOptimizationStrategy}.
 */
public class TemporalOptimizerTest {

    @Test
    public void shouldMatchBruteForceCountsExactlyInIntervalTreeAfterRandomMutations() {
        final IntervalTree<Integer> tree = new IntervalTree<>();
        final List<long[]> active = new ArrayList<>(); // [start, end, id]
        final Random rnd = new Random(12345L);

        for (int id = 0; id < 400; id++) {
            final long s = rnd.nextInt(200) * 10L;
            final long e = s + (1 + rnd.nextInt(50)) * 10L;
            tree.put(s, e, id);
            active.add(new long[]{s, e, id});
        }
        // Duplicate-key insertions on same (s, e) with different ids
        for (int id = 400; id < 440; id++) {
            final long[] base = active.get(id - 400);
            tree.put(base[0], base[1], id);
            active.add(new long[]{base[0], base[1], id});
        }
        // Delete 150 entries randomly (exercising 0, 1, and 2-child AVL removals)
        for (int k = 0; k < 150; k++) {
            final int idx = rnd.nextInt(active.size());
            final long[] rem = active.remove(idx);
            tree.remove(rem[0], rem[1], (int) rem[2]);
        }

        assertEquals(active.size(), tree.totalEntries());

        for (int q = 0; q < 50; q++) {
            final long qS = rnd.nextInt(220) * 10L;
            final long qE = qS + (1 + rnd.nextInt(80)) * 10L;

            int bfBeforeS = 0, bfAtOrBeforeS = 0, bfAfterE = 0, bfAtOrAfterE = 0;
            int bfExactS = 0, bfExactE = 0, bfEndBeforeS = 0, bfEndAtOrBeforeS = 0, bfOverlaps = 0, bfPoint = 0;
            for (final long[] iv : active) {
                final long s = iv[0], e = iv[1];
                if (s < qS) bfBeforeS++;
                if (s <= qS) bfAtOrBeforeS++;
                if (s > qE) bfAfterE++;
                if (s >= qE) bfAtOrAfterE++;
                if (s == qS) bfExactS++;
                if (e == qE) bfExactE++;
                if (e < qS) bfEndBeforeS++;
                if (e <= qS) bfEndAtOrBeforeS++;
                if (s < qE && e > qS) bfOverlaps++;
                if (s <= qS && qS < e) bfPoint++;
            }

            assertEquals(bfBeforeS, tree.countStartingBefore(qS));
            assertEquals(bfAtOrBeforeS, tree.countStartingAtOrBefore(qS));
            assertEquals(bfAfterE, tree.countStartingAfter(qE));
            assertEquals(bfAtOrAfterE, tree.countStartingAtOrAfter(qE));
            assertEquals(bfExactS, tree.countByStartTime(qS));
            assertEquals(bfExactE, tree.countByEndTime(qE));
            assertEquals(bfEndBeforeS, tree.countEndingBefore(qS));
            assertEquals(bfEndAtOrBeforeS, tree.countEndingAtOrBefore(qS));
            assertEquals(bfOverlaps, tree.countOverlaps(qS, qE));
            assertEquals(bfPoint, tree.countOverlaps(qS, qS));
        }
    }

    @Test
    public void shouldSwitchBetweenIndexAndScanViaCostBasedRouting() {
        final TinkerGraph graph = TinkerGraph.open();
        try {
            graph.createIndex(Lifetime.TEMPORAL_INTERVALS, Edge.class);
            final GraphTraversalSource g = graph.traversal();
            final Vertex u = g.addV("n").next();
            final Vertex v = g.addV("n").next();

            // 1,000 multi-interval edges (k=3 -> 3,000 intervals) spread uniformly across [0, 100_000)
            for (int i = 0; i < 1000; i++) {
                final long base = i * 100L;
                final Lifetime lt = Lifetime.from(base, base + 20L)
                        .addInterval(base + 30L, base + 50L)
                        .addInterval(base + 60L, base + 80L);
                g.addE("e").from(u).to(v).lifetime(lt).iterate();
            }

            // 1. Selective query (1% -> ~30 interval entries << 1,000 / 1.33): must use index
            final Lifetime narrow = Lifetime.from(50_000L, 51_000L);
            final GraphTraversal<Edge, Edge> tNarrow = g.E().temporalDuring(narrow).with(Temporal.ANY);
            final List<Edge> resNarrow = tNarrow.toList();
            final TinkerGraphStep<?, ?> stepNarrow = (TinkerGraphStep<?, ?>) tNarrow.asAdmin().getStartStep();
            assertTrue("Expected selective query to use temporal index", stepNarrow.wasLastExecutionTemporalIndexed());
            final long expectedNarrow = g.withoutStrategies(TemporalIndexOptimizationStrategy.class)
                    .E().temporalDuring(narrow).with(Temporal.ANY).count().next();
            assertEquals(expectedNarrow, resNarrow.size());

            // 2. Non-selective query (60% -> ~1,800 interval entries >= 1,000 / 1.33): must choose scan
            final Lifetime wide = Lifetime.from(20_000L, 80_000L);
            final GraphTraversal<Edge, Edge> tWide = g.E().temporalDuring(wide).with(Temporal.ANY);
            final List<Edge> resWide = tWide.toList();
            final TinkerGraphStep<?, ?> stepWide = (TinkerGraphStep<?, ?>) tWide.asAdmin().getStartStep();
            assertFalse("Expected high-selectivity query to fall back to sequential scan", stepWide.wasLastExecutionTemporalIndexed());
            final long expectedWide = g.withoutStrategies(TemporalIndexOptimizationStrategy.class)
                    .E().temporalDuring(wide).with(Temporal.ANY).count().next();
            assertEquals(expectedWide, resWide.size());

            // 3. Rule-based override forces index even at 60%
            final GraphTraversal<Edge, Edge> tForced = g.withStrategies(
                    TemporalIndexOptimizationStrategy.build().costBased(false).create())
                    .E().temporalDuring(wide).with(Temporal.ANY);
            final List<Edge> resForced = tForced.toList();
            final TinkerGraphStep<?, ?> stepForced = (TinkerGraphStep<?, ?>) tForced.asAdmin().getStartStep();
            assertTrue("Expected rule-based override to force index", stepForced.wasLastExecutionTemporalIndexed());
            assertEquals(expectedWide, resForced.size());
        } finally {
            graph.close();
        }
    }

    @Test
    public void shouldFuseConvexDisjunctionsAndRespectQuantifierSoundness() {
        final TinkerGraph graph = TinkerGraph.open();
        try {
            graph.createIndex(Lifetime.TEMPORAL_INTERVALS, Edge.class);
            final GraphTraversalSource g = graph.traversal();
            final GraphTraversalSource gUnopt = g.withoutStrategies(TemporalAlgebraicOptimizationStrategy.class);
            final Vertex u = g.addV("n").next();
            final Vertex v = g.addV("n").next();

            // Multi-interval edges including straddling [100,200) + [600,700), plus static UNBOUNDED edge
            g.addE("e").from(u).to(v).lifetime(100L, 200L).addInterval(600L, 700L).iterate(); // straddles [300, 500)
            g.addE("e").from(u).to(v).lifetime(200L, 300L).iterate(); // meets [300, 500)
            g.addE("e").from(u).to(v).lifetime(250L, 400L).iterate(); // overlaps [300, 500)
            g.addE("e").from(u).to(v).lifetime(320L, 450L).iterate(); // during [300, 500)
            g.addE("e").from(u).to(v).lifetime(500L, 650L).iterate(); // metBy [300, 500)
            g.addE("e").from(u).to(v).lifetime(700L, 800L).iterate(); // after [300, 500)
            g.addE("e").from(u).to(v).iterate();                      // static UNBOUNDED

            final Lifetime ref = Lifetime.from(300L, 500L);

            // 1. Convex .or(before, meets, overlaps) under ANY -> fused into single convex HasStep folded into TinkerGraphStep
            final GraphTraversal<Edge, Edge> fusedOr = g.E().or(
                    __.temporalBefore(ref).with(Temporal.ANY),
                    __.temporalMeets(ref).with(Temporal.ANY),
                    __.temporalOverlaps(ref).with(Temporal.ANY));
            fusedOr.asAdmin().applyStrategies();
            assertFalse("OrStep should be fused away", TraversalHelper.hasStepOfClass(OrStep.class, fusedOr.asAdmin()));
            final Set<Object> optIds = new HashSet<>();
            fusedOr.forEachRemaining(e -> optIds.add(e.id()));

            final Set<Object> unoptIds = new HashSet<>();
            gUnopt.E().or(
                    __.temporalBefore(ref).with(Temporal.ANY),
                    __.temporalMeets(ref).with(Temporal.ANY),
                    __.temporalOverlaps(ref).with(Temporal.ANY)).forEachRemaining(e -> unoptIds.add(e.id()));
            assertEquals("Fused convex .or() must match unoptimized .or() exactly", unoptIds, optIds);
            assertEquals(3, optIds.size());

            // 2. Non-convex .or(before, after) under ANY must NOT be fused
            final GraphTraversal<Edge, Edge> nonConvexOr = g.E().or(
                    __.temporalBefore(ref).with(Temporal.ANY),
                    __.temporalAfter(ref).with(Temporal.ANY));
            nonConvexOr.asAdmin().applyStrategies();
            assertTrue("Non-convex .or() must remain an OrStep", TraversalHelper.hasStepOfClass(OrStep.class, nonConvexOr.asAdmin()));
            assertEquals(
                    gUnopt.E().or(__.temporalBefore(ref).with(Temporal.ANY), __.temporalAfter(ref).with(Temporal.ANY)).count().next().intValue(),
                    nonConvexOr.toList().size());

            // 3. Conjunctive ANY: before(ref).with(ANY).after(ref).with(ANY) must NOT be pruned (straddling edge matches!)
            final GraphTraversal<Edge, Edge> conjAny = g.E()
                    .temporalBefore(ref).with(Temporal.ANY)
                    .temporalAfter(ref).with(Temporal.ANY);
            conjAny.asAdmin().applyStrategies();
            assertFalse("Conjunctive ANY must never be pruned to NoneStep",
                    TraversalHelper.hasStepOfClass(NoneStep.class, conjAny.asAdmin()));
            assertEquals(1, conjAny.toList().size());

            // 4. Conjunctive ALL same-target contradiction -> pruned to NoneStep
            final GraphTraversal<Edge, Edge> sameTargetContra = g.E().temporalBefore(ref).temporalDuring(ref);
            sameTargetContra.asAdmin().applyStrategies();
            assertTrue("Contradictory ALL steps must prune to NoneStep",
                    TraversalHelper.hasStepOfClass(NoneStep.class, sameTargetContra.asAdmin()));
            assertEquals(0, sameTargetContra.toList().size());
            assertEquals(0L, gUnopt.E().temporalBefore(ref).temporalDuring(ref).count().next().longValue());

            // 5. Cross-target ALL contradiction: after([600, 700)) AND before([300, 500)) -> pruned to NoneStep
            final Lifetime late = Lifetime.from(600L, 700L);
            final GraphTraversal<Edge, Edge> crossTargetContra = g.E().temporalAfter(late).temporalBefore(ref);
            crossTargetContra.asAdmin().applyStrategies();
            assertTrue("Cross-target contradictory ALL steps must prune to NoneStep",
                    TraversalHelper.hasStepOfClass(NoneStep.class, crossTargetContra.asAdmin()));
            assertEquals(0, crossTargetContra.toList().size());
            assertEquals(0L, gUnopt.E().temporalAfter(late).temporalBefore(ref).count().next().longValue());

            // 6. Conjunctive ALL convex intersection: [precedes..during] \cap [overlaps..succeeds] = [overlaps..during]
            final GraphTraversal<Edge, Edge> conjConvex = g.E()
                    .has(Lifetime.TEMPORAL_INTERVALS, TemporalP.between(Temporal.precedes, Temporal.during, ref))
                    .has(Lifetime.TEMPORAL_INTERVALS, TemporalP.between(Temporal.overlaps, Temporal.succeeds, ref));
            final Set<Object> conjOptIds = new HashSet<>();
            conjConvex.forEachRemaining(e -> conjOptIds.add(e.id()));
            final Set<Object> conjUnoptIds = new HashSet<>();
            gUnopt.E()
                    .has(Lifetime.TEMPORAL_INTERVALS, TemporalP.between(Temporal.precedes, Temporal.during, ref))
                    .has(Lifetime.TEMPORAL_INTERVALS, TemporalP.between(Temporal.overlaps, Temporal.succeeds, ref))
                    .forEachRemaining(e -> conjUnoptIds.add(e.id()));
            assertEquals(conjUnoptIds, conjOptIds);
            assertEquals(2, conjOptIds.size()); // overlaps + during
        } finally {
            graph.close();
        }
    }

    @Test
    public void shouldSupportConvexIndexAndCostRoutingOnTransactionalGraph() {
        final TinkerTransactionGraph txGraph = TinkerTransactionGraph.open();
        try {
            txGraph.createIndex(Lifetime.TEMPORAL_INTERVALS, Edge.class);
            final GraphTraversalSource g = txGraph.traversal();
            final Vertex u = g.addV("n").next();
            final Vertex v = g.addV("n").next();
            for (int i = 0; i < 200; i++) {
                final long s = i * 100L;
                g.addE("e").from(u).to(v).lifetime(s, s + 40L).iterate();
            }
            txGraph.tx().commit();

            final Lifetime ref = Lifetime.from(5_000L, 5_500L);
            final long idxCount = g.E().or(
                    __.temporalOverlaps(ref).with(Temporal.ANY),
                    __.temporalDuring(ref).with(Temporal.ANY),
                    __.temporalStarts(ref).with(Temporal.ANY),
                    __.temporalFinishes(ref).with(Temporal.ANY),
                    __.temporalEquals(ref).with(Temporal.ANY)).count().next();
            final long scanCount = g.withoutStrategies(
                    TemporalIndexOptimizationStrategy.class, TemporalAlgebraicOptimizationStrategy.class)
                    .E().or(
                            __.temporalOverlaps(ref).with(Temporal.ANY),
                            __.temporalDuring(ref).with(Temporal.ANY),
                            __.temporalStarts(ref).with(Temporal.ANY),
                            __.temporalFinishes(ref).with(Temporal.ANY),
                            __.temporalEquals(ref).with(Temporal.ANY)).count().next();
            assertEquals(scanCount, idxCount);
            txGraph.tx().commit();
        } finally {
            txGraph.close();
        }
    }

    @Test
    public void shouldScaleEffectiveCostRatioWithTreeSizeAndIntervalMultiplicity() {
        final double cStep = TemporalIndexOptimizationStrategy.DEFAULT_COST_RATIO;
        final double cIv = TemporalIndexOptimizationStrategy.DEFAULT_INTERVAL_COST;
        // Per-candidate ratio grows smoothly with log2(M) for single-interval graphs (no cache-size thresholds)
        final double r200k = TinkerGraphStep.computeEffectiveCostRatio(cStep, cIv, 200_000, 1.0d);
        final double rSf1 = TinkerGraphStep.computeEffectiveCostRatio(cStep, cIv, 21_140_212, 1.0d);
        assertTrue(rSf1 > r200k);
        // LDBC SF1 (k=1, M=21.14M): 39.4% Intersects (8.32M candidates) routes to SCAN, 0.20% Before stays INDEX
        assertTrue("39.4% selectivity must exceed scan threshold", 8_320_000 * rSf1 >= 21_140_212);
        assertTrue("0.20% selectivity must remain indexed", 41_700 * rSf1 < 21_140_212);
        // Multi-interval candidates are cheaper per interval entry: ratio falls as k grows at fixed N
        final double rK3 = TinkerGraphStep.computeEffectiveCostRatio(cStep, cIv, 1_500_000, 3.0d);
        final double rK25 = TinkerGraphStep.computeEffectiveCostRatio(cStep, cIv, 5_000_000, 25.0d);
        assertTrue(rK25 < rK3 && rK3 < rSf1);
        // N=500K, k=3 (Fig. 4): 25% (~375K interval hits) stays INDEX, 50% (~750K) routes to SCAN
        assertTrue(375_000 * rK3 < 500_000);
        assertTrue(750_000 * rK3 >= 500_000);
        // Degenerate inputs are clamped (M >= 2, k >= 1)
        assertEquals(cIv + cStep, TinkerGraphStep.computeEffectiveCostRatio(cStep, cIv, 0, 0.0d), 1e-9);
    }
}
