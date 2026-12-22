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

import org.apache.tinkerpop.gremlin.process.computer.ComputerResult;
import org.apache.tinkerpop.gremlin.process.computer.ranking.pagerank.TemporalPageRankVertexProgram;
import org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalPathTarget;
import org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.TemporalShortestPath;
import org.apache.tinkerpop.gremlin.process.traversal.Path;
import org.apache.tinkerpop.gremlin.process.traversal.TemporalP;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.TemporalPageRank;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalHelper;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Graph;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.VertexProperty;
import org.apache.tinkerpop.gremlin.structure.io.gryo.GryoMapper;
import org.apache.tinkerpop.gremlin.structure.io.gryo.GryoReader;
import org.apache.tinkerpop.gremlin.structure.io.gryo.GryoVersion;
import org.apache.tinkerpop.gremlin.structure.io.gryo.GryoWriter;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;
import org.apache.tinkerpop.gremlin.structure.util.TransactionException;
import org.apache.tinkerpop.gremlin.structure.util.reference.ReferenceFactory;
import org.apache.tinkerpop.gremlin.tinkergraph.process.traversal.step.sideEffect.TinkerGraphStep;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.AbstractTinkerGraph;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerGraph;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerTransactionGraph;
import org.javatuples.Pair;
import org.javatuples.Triplet;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * End-to-end tests covering:
 * <ol>
 *   <li>Multi-element ACID isolation &amp; temporal write-skew prevention on {@link TinkerTransactionGraph}</li>
 *   <li>Transactional {@code IntervalTree} indexing on {@link TinkerTransactionGraph}</li>
 *   <li>Distributed OLAP {@link TemporalPageRankVertexProgram} parity with OLTP {@code temporalPageRank()}</li>
 * </ol>
 */
public class TemporalProductionHardeningTest {

    // ════════════════════════════════════════════════════════════════════════
    // A. ACID & CONCURRENCY ISOLATION FOR LIFETIME CASCADES
    // ════════════════════════════════════════════════════════════════════════

    @Test
    public void shouldLeaveGraphCleanWhenSoftDropCascadeFailsOnTransactionalGraph() {
        final TinkerTransactionGraph graph = TinkerTransactionGraph.open();
        final GraphTraversalSource g = graph.traversal();

        final Vertex v1 = g.addV("person").property("name", "v1").lifetime(1000L, 5000L)
                .lifetimeProperty("role", "eng", 1000L, 4000L).next();
        final Vertex v2 = g.addV("person").property("name", "v2").lifetime(1000L, 5000L).next();
        final Vertex v3 = g.addV("person").property("name", "v3").lifetime(1000L, 5000L).next();
        final Edge eOk = g.addE("knows").from(v1).to(v2).lifetime(1000L, 4000L).next();
        final Edge eFail = g.addE("knows").from(v1).to(v3).lifetime(3000L, 5000L).next();
        graph.tx().commit();

        try {
            // Soft drop [3000, 5000) would empty eFail -> must fail with ZERO mutations to v1, role, or eOk
            g.V(v1.id()).dropInterval(3000L, 5000L, Lifetime.DropMode.SOFT).iterate();
            fail("Expected IllegalArgumentException for soft drop emptying incident edge");
        } catch (final IllegalArgumentException expected) {
            graph.tx().rollback();
        }

        assertEquals(Lifetime.from(1000L, 5000L), Lifetime.fromProperties(g.V(v1.id()).next()));
        assertEquals(Lifetime.from(1000L, 4000L), Lifetime.fromProperties(g.E(eOk.id()).next()));
        assertEquals(Lifetime.from(3000L, 5000L), Lifetime.fromProperties(g.E(eFail.id()).next()));
        assertEquals(Lifetime.from(1000L, 4000L), Lifetime.fromProperties(g.V(v1.id()).next().property("role")));
        graph.tx().rollback();
    }

    @Test
    public void shouldPreventWriteSkewBetweenConcurrentVertexNarrowingAndEdgeWidening() throws Exception {
        final TinkerTransactionGraph graph = TinkerTransactionGraph.open();
        final GraphTraversalSource g = graph.traversal();

        final Vertex v1 = g.addV("person").property("name", "v1").lifetime(0L, 1000L).next();
        final Vertex v2 = g.addV("person").property("name", "v2").lifetime(0L, 1000L).next();
        final Edge e = g.addE("knows").from(v1).to(v2).lifetime(200L, 400L).next();
        graph.tx().commit();

        final CountDownLatch bothMutated = new CountDownLatch(2);
        final CountDownLatch tx1Committed = new CountDownLatch(1);
        final AtomicReference<Throwable> tx2Error = new AtomicReference<>();

        final ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            final Future<?> f1 = exec.submit(() -> {
                try {
                    final GraphTraversalSource g1 = graph.traversal();
                    // Narrow v1 to [0, 500); existing e [200, 400) fits so tx1 does NOT modify e
                    try {
                        g1.V(v1.id()).lifetime(0L, 500L).iterate();
                    } finally {
                        bothMutated.countDown();
                    }
                    try {
                        assertTrue(bothMutated.await(5, TimeUnit.SECONDS));
                    } catch (final InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    graph.tx().commit();
                } finally {
                    tx1Committed.countDown();
                }
            });

            final Future<?> f2 = exec.submit(() -> {
                try {
                    final GraphTraversalSource g2 = graph.traversal();
                    // Concurrently widen e to [200, 800) against v1's pre-commit snapshot [0, 1000)
                    try {
                        g2.E(e.id()).lifetime(200L, 800L).iterate();
                    } finally {
                        bothMutated.countDown();
                    }
                    assertTrue(bothMutated.await(5, TimeUnit.SECONDS));
                    assertTrue(tx1Committed.await(5, TimeUnit.SECONDS));
                    graph.tx().commit();
                } catch (final Throwable t) {
                    tx2Error.set(t);
                    if (graph.tx().isOpen()) {
                        graph.tx().rollback();
                    }
                }
            });

            f1.get(10, TimeUnit.SECONDS);
            f2.get(10, TimeUnit.SECONDS);
        } finally {
            exec.shutdownNow();
        }

        assertTrue("Expected TransactionException preventing write-skew, got: " + tx2Error.get(),
                tx2Error.get() instanceof TransactionException);

        // Final committed state must strictly preserve referential integrity (e subset of v1)
        final Lifetime committedV1 = Lifetime.fromProperties(g.V(v1.id()).next());
        final Lifetime committedE = Lifetime.fromProperties(g.E(e.id()).next());
        assertEquals(Lifetime.from(0L, 500L), committedV1);
        assertEquals(Lifetime.from(200L, 400L), committedE);
        assertTrue(committedV1.contains(committedE));
        graph.tx().rollback();
    }

    @Test
    public void shouldPreventWriteSkewInReversedCommitOrderEdgeWidensFirst() throws Exception {
        final TinkerTransactionGraph graph = TinkerTransactionGraph.open();
        final GraphTraversalSource g = graph.traversal();

        final Vertex v1 = g.addV("person").property("name", "v1").lifetime(0L, 1000L).next();
        final Vertex v2 = g.addV("person").property("name", "v2").lifetime(0L, 1000L).next();
        final Edge e = g.addE("knows").from(v1).to(v2).lifetime(200L, 400L).next();
        graph.tx().commit();

        final CountDownLatch bothMutated = new CountDownLatch(2);
        final CountDownLatch txEdgeCommitted = new CountDownLatch(1);
        final AtomicReference<Throwable> txVertexError = new AtomicReference<>();

        final ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            final Future<?> fEdge = exec.submit(() -> {
                try {
                    try {
                        graph.traversal().E(e.id()).lifetime(200L, 800L).iterate();
                    } finally {
                        bothMutated.countDown();
                    }
                    try {
                        assertTrue(bothMutated.await(5, TimeUnit.SECONDS));
                    } catch (final InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    graph.tx().commit();
                } finally {
                    txEdgeCommitted.countDown();
                }
            });

            final Future<?> fVertex = exec.submit(() -> {
                try {
                    try {
                        graph.traversal().V(v1.id()).lifetime(0L, 500L).iterate();
                    } finally {
                        bothMutated.countDown();
                    }
                    assertTrue(bothMutated.await(5, TimeUnit.SECONDS));
                    assertTrue(txEdgeCommitted.await(5, TimeUnit.SECONDS));
                    graph.tx().commit();
                } catch (final Throwable t) {
                    txVertexError.set(t);
                    if (graph.tx().isOpen()) {
                        graph.tx().rollback();
                    }
                }
            });

            fEdge.get(10, TimeUnit.SECONDS);
            fVertex.get(10, TimeUnit.SECONDS);
        } finally {
            exec.shutdownNow();
        }

        assertTrue("Expected TransactionException when vertex narrowing commits after concurrent edge widening, got: " + txVertexError.get(),
                txVertexError.get() instanceof TransactionException);

        final Lifetime committedV1 = Lifetime.fromProperties(g.V(v1.id()).next());
        final Lifetime committedE = Lifetime.fromProperties(g.E(e.id()).next());
        assertEquals(Lifetime.from(0L, 1000L), committedV1);
        assertEquals(Lifetime.from(200L, 800L), committedE);
        assertTrue(committedV1.contains(committedE));
        graph.tx().rollback();
    }

    @Test
    public void shouldPreventWriteSkewOnUntimedEdgeBetweenConcurrentlyNarrowedEndpoints() throws Exception {
        final TinkerTransactionGraph graph = TinkerTransactionGraph.open();
        final GraphTraversalSource g = graph.traversal();

        final Vertex v1 = g.addV("person").property("name", "v1").lifetime(0L, 1000L).next();
        final Vertex v2 = g.addV("person").property("name", "v2").lifetime(0L, 1000L).next();
        g.addE("knows").from(v1).to(v2).next(); // untimed edge inherits v1 ∩ v2
        graph.tx().commit();

        final CountDownLatch bothMutated = new CountDownLatch(2);
        final CountDownLatch tx1Committed = new CountDownLatch(1);
        final AtomicReference<Throwable> tx2Error = new AtomicReference<>();

        final ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            final Future<?> f1 = exec.submit(() -> {
                try {
                    final GraphTraversalSource g1 = graph.traversal();
                    try {
                        g1.V(v1.id()).lifetime(0L, 400L).iterate();
                    } finally {
                        bothMutated.countDown();
                    }
                    try {
                        assertTrue(bothMutated.await(5, TimeUnit.SECONDS));
                    } catch (final InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    graph.tx().commit();
                } finally {
                    tx1Committed.countDown();
                }
            });

            final Future<?> f2 = exec.submit(() -> {
                try {
                    final GraphTraversalSource g2 = graph.traversal();
                    try {
                        g2.V(v2.id()).lifetime(600L, 1000L).iterate();
                    } finally {
                        bothMutated.countDown();
                    }
                    assertTrue(bothMutated.await(5, TimeUnit.SECONDS));
                    assertTrue(tx1Committed.await(5, TimeUnit.SECONDS));
                    graph.tx().commit();
                } catch (final Throwable t) {
                    tx2Error.set(t);
                    if (graph.tx().isOpen()) {
                        graph.tx().rollback();
                    }
                }
            });

            f1.get(10, TimeUnit.SECONDS);
            f2.get(10, TimeUnit.SECONDS);
        } finally {
            exec.shutdownNow();
        }

        assertTrue("Expected TransactionException preventing disjoint endpoints on untimed edge, got: " + tx2Error.get(),
                tx2Error.get() instanceof TransactionException);

        final Lifetime committedV1 = Lifetime.fromProperties(g.V(v1.id()).next());
        final Lifetime committedV2 = Lifetime.fromProperties(g.V(v2.id()).next());
        assertFalse("Untimed edge endpoints must still overlap", committedV1.intersection(committedV2).isEmpty());
        graph.tx().rollback();
    }

    @Test
    public void shouldAllowNonConflictingConcurrentNonTemporalPropertyUpdate() throws Exception {
        final TinkerTransactionGraph graph = TinkerTransactionGraph.open();
        final GraphTraversalSource g = graph.traversal();

        final Vertex v1 = g.addV("person").property("name", "v1").lifetime(0L, 1000L).next();
        final Vertex v2 = g.addV("person").property("name", "v2").lifetime(0L, 1000L).next();
        g.addE("knows").from(v1).to(v2).lifetime(200L, 400L).next();
        graph.tx().commit();

        final CountDownLatch bothMutated = new CountDownLatch(2);
        final CountDownLatch tx1Committed = new CountDownLatch(1);
        final ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            final Future<?> f1 = exec.submit(() -> {
                try {
                    try {
                        graph.traversal().V(v2.id()).property("name", "v2-updated").iterate();
                    } finally {
                        bothMutated.countDown();
                    }
                    try {
                        assertTrue(bothMutated.await(5, TimeUnit.SECONDS));
                    } catch (final InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    graph.tx().commit();
                } finally {
                    tx1Committed.countDown();
                }
            });

            final Future<?> f2 = exec.submit(() -> {
                try {
                    graph.traversal().V(v1.id()).lifetime(0L, 800L).iterate();
                } finally {
                    bothMutated.countDown();
                }
                try {
                    assertTrue(bothMutated.await(5, TimeUnit.SECONDS));
                    assertTrue(tx1Committed.await(5, TimeUnit.SECONDS));
                } catch (final InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                graph.tx().commit();
            });

            f1.get(10, TimeUnit.SECONDS);
            f2.get(10, TimeUnit.SECONDS);
        } finally {
            exec.shutdownNow();
        }

        assertEquals(Lifetime.from(0L, 800L), Lifetime.fromProperties(g.V(v1.id()).next()));
        assertEquals("v2-updated", g.V(v2.id()).values("name").next());
        graph.tx().rollback();
    }

    @Test
    public void shouldRejectConcurrentStructureApiLifetimeWriteSkewWithoutPriorRead() throws Exception {
        final TinkerTransactionGraph graph = TinkerTransactionGraph.open();
        final GraphTraversalSource g = graph.traversal();

        final Vertex v1Init = g.addV("person").property("name", "v1").lifetime(1000L, 5000L).next();
        final Vertex v2Init = g.addV("person").property("name", "v2").lifetime(1000L, 5000L).next();
        final Edge eInit = g.addE("knows").from(v1Init).to(v2Init).lifetime(1000L, 2000L).next();
        final Object v1Id = v1Init.id();
        final Object eId = eInit.id();
        graph.tx().commit();

        final CountDownLatch bothMutated = new CountDownLatch(2);
        final CountDownLatch tx1Committed = new CountDownLatch(1);
        final AtomicReference<Throwable> tx2Error = new AtomicReference<>();

        final ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            final Future<?> f1 = exec.submit(() -> {
                try {
                    try {
                        final Vertex v1 = graph.vertices(v1Id).next();
                        v1.property(Lifetime.TEMPORAL_INTERVALS, "1000:2000");
                    } finally {
                        bothMutated.countDown();
                    }
                    try {
                        assertTrue(bothMutated.await(5, TimeUnit.SECONDS));
                    } catch (final InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    graph.tx().commit();
                } finally {
                    tx1Committed.countDown();
                }
            });

            final Future<?> f2 = exec.submit(() -> {
                try {
                    try {
                        final Edge e = graph.edges(eId).next();
                        // Widen e via Structure API without reading v1 in tx2
                        e.property(Lifetime.TEMPORAL_INTERVALS, "1000:4000");
                    } finally {
                        bothMutated.countDown();
                    }
                    assertTrue(bothMutated.await(5, TimeUnit.SECONDS));
                    assertTrue(tx1Committed.await(5, TimeUnit.SECONDS));
                    graph.tx().commit();
                } catch (final Throwable t) {
                    tx2Error.set(t);
                    if (graph.tx().isOpen()) {
                        graph.tx().rollback();
                    }
                }
            });

            f1.get(10, TimeUnit.SECONDS);
            f2.get(10, TimeUnit.SECONDS);
        } finally {
            exec.shutdownNow();
        }

        assertTrue("Expected TransactionException preventing Structure API write-skew without prior read, got: " + tx2Error.get(),
                tx2Error.get() instanceof TransactionException);

        final Lifetime committedV1 = Lifetime.fromProperties(g.V(v1Id).next());
        final Lifetime committedE = Lifetime.fromProperties(g.E(eId).next());
        assertEquals(Lifetime.from(1000L, 2000L), committedV1);
        assertEquals(Lifetime.from(1000L, 2000L), committedE);
        assertTrue(committedV1.contains(committedE));
        graph.tx().rollback();
    }

    // ════════════════════════════════════════════════════════════════════════
    // B. TRANSACTIONAL TEMPORAL INDEXING ON TINKERTRANSACTIONGRAPH
    // ════════════════════════════════════════════════════════════════════════

    @Test
    public void shouldUseTemporalIndexWithFullParityOnTinkerTransactionGraph() {
        final TinkerTransactionGraph indexed = TinkerTransactionGraph.open();
        final TinkerTransactionGraph unindexed = TinkerTransactionGraph.open();
        indexed.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
        indexed.createIndex(Lifetime.TEMPORAL_INTERVALS, Edge.class);

        for (final TinkerTransactionGraph graph : new TinkerTransactionGraph[]{indexed, unindexed}) {
            final GraphTraversalSource g = graph.traversal();
            final Vertex a = g.addV("person").property("name", "a").lifetime(1000L, 2000L).next();
            final Vertex b = g.addV("person").property("name", "b").lifetime(2000L, 3000L).next();
            final Vertex c = g.addV("person").property("name", "c").lifetime(2500L, 4000L).addInterval(6000L, 7000L).next();
            final Vertex d = g.addV("person").property("name", "d").lifetime(5000L, 6000L).next();
            final Vertex s = g.addV("person").property("name", "static").next(); // open-world UNBOUNDED
            g.addE("link").from(a).to(s).property("name", "e1").lifetime(1200L, 1800L).next();
            g.addE("link").from(b).to(s).property("name", "e2").lifetime(2000L, 2500L).next();
            g.addE("link").from(s).to(s).property("name", "eStatic").next();
            graph.tx().commit();
        }

        final GraphTraversalSource gi = indexed.traversal();
        final GraphTraversalSource gu = unindexed.traversal();

        // Verify TinkerGraphStep actually binds to the temporal index on TinkerTransactionGraph
        final Lifetime q = Lifetime.from(2000L, 3000L);
        final GraphTraversal<Vertex, Vertex> probe = gi.V().temporalOverlaps(q);
        probe.asAdmin().applyStrategies();
        final TinkerGraphStep<?, ?> step = TraversalHelper.getStepsOfClass(TinkerGraphStep.class, probe.asAdmin()).get(0);
        assertNotNull("TinkerTransactionGraph should use IntervalTree index for temporalOverlaps",
                step.getIndexAllenStep(Vertex.class));

        assertEquals(new HashSet<>(gu.V().temporalIntersects(q).values("name").toList()),
                new HashSet<>(gi.V().temporalIntersects(q).values("name").toList()));
        assertEquals(new HashSet<>(gu.V().temporalOverlaps(q).values("name").toList()),
                new HashSet<>(gi.V().temporalOverlaps(q).values("name").toList()));
        assertEquals(new HashSet<>(gu.V().temporalBefore(q).values("name").toList()),
                new HashSet<>(gi.V().temporalBefore(q).values("name").toList()));
        assertEquals(new HashSet<>(gu.V().temporalMeets(q).values("name").toList()),
                new HashSet<>(gi.V().temporalMeets(q).values("name").toList()));
        assertEquals(new HashSet<>(gu.V().temporalAfter(q).values("name").toList()),
                new HashSet<>(gi.V().temporalAfter(q).values("name").toList()));
        assertEquals(new HashSet<>(gu.V().temporalMetBy(q).values("name").toList()),
                new HashSet<>(gi.V().temporalMetBy(q).values("name").toList()));
        assertEquals(new HashSet<>(gu.V().temporalContains(q).values("name").toList()),
                new HashSet<>(gi.V().temporalContains(q).values("name").toList()));
        assertEquals(new HashSet<>(gu.V().temporalDisjoint(q).values("name").toList()),
                new HashSet<>(gi.V().temporalDisjoint(q).values("name").toList()));
        assertEquals(new HashSet<>(gu.V().has(Lifetime.TEMPORAL_INTERVALS, TemporalP.overlaps(q).negate()).values("name").toList()),
                new HashSet<>(gi.V().has(Lifetime.TEMPORAL_INTERVALS, TemporalP.overlaps(q).negate()).values("name").toList()));
        final Lifetime eq = Lifetime.from(1500L, 2200L);
        assertEquals(new HashSet<>(gu.E().temporalIntersects(eq).values("name").toList()),
                new HashSet<>(gi.E().temporalIntersects(eq).values("name").toList()));

        indexed.tx().rollback();
        unindexed.tx().rollback();
    }

    @Test
    public void shouldIsolateUncommittedWritesAndRollbackOnTransactionalTemporalIndex() throws Exception {
        final TinkerTransactionGraph graph = TinkerTransactionGraph.open();
        graph.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
        final GraphTraversalSource g = graph.traversal();
        final Lifetime early = Lifetime.from(1000L, 2000L);
        final Lifetime late = Lifetime.from(5000L, 6000L);

        final Vertex existing = g.addV("person").property("name", "existing").lifetime(1000L, 2000L).next();
        final Vertex steady = g.addV("person").property("name", "steady").lifetime(1200L, 1800L).next();
        graph.tx().commit();

        // Start uncommitted modifications in current thread:
        // 1) Add new vertex in [1000, 2000)
        // 2) Move existing to [5000, 6000)
        // 3) Modify ONLY a non-temporal property on steady (must remain visible to temporal index query!)
        g.addV("person").property("name", "draft").lifetime(1100L, 1900L).next();
        g.V(existing.id()).lifetime(5000L, 6000L).iterate();
        g.V(steady.id()).property("name", "steady-renamed").iterate();

        // Current thread sees draft + steady-renamed in [1000, 2000), and existing moved to [5000, 6000)
        final Set<Object> txViewEarly = new HashSet<>(g.V().temporalIntersects(early).values("name").toList());
        assertEquals(new HashSet<>(java.util.Arrays.asList("draft", "steady-renamed")), txViewEarly);
        final Set<Object> txViewLate = new HashSet<>(g.V().temporalIntersects(late).values("name").toList());
        assertEquals(new HashSet<>(java.util.Collections.singletonList("existing")), txViewLate);

        // Concurrent reader thread MUST see only committed state!
        final ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            final Set<Object> otherEarly = exec.submit(() -> {
                try {
                    return new HashSet<>(graph.traversal().V().temporalIntersects(early).values("name").toList());
                } finally {
                    graph.tx().rollback();
                }
            }).get(5, TimeUnit.SECONDS);
            final Set<Object> otherLate = exec.submit(() -> {
                try {
                    return new HashSet<>(graph.traversal().V().temporalIntersects(late).values("name").toList());
                } finally {
                    graph.tx().rollback();
                }
            }).get(5, TimeUnit.SECONDS);

            assertEquals(new HashSet<>(java.util.Arrays.asList("existing", "steady")), otherEarly);
            assertTrue(otherLate.isEmpty());

            // Rollback current thread -> restores original indexed view
            graph.tx().rollback();
            assertEquals(new HashSet<>(java.util.Arrays.asList("existing", "steady")),
                    new HashSet<>(g.V().temporalIntersects(early).values("name").toList()));
            assertTrue(g.V().temporalIntersects(late).toList().isEmpty());
            graph.tx().rollback();

            // Commit a new vertex & verify other thread sees it via temporal index
            g.addV("person").property("name", "committed-late").lifetime(5000L, 6000L).next();
            graph.tx().commit();
            final Set<Object> afterCommit = exec.submit(() -> {
                try {
                    return new HashSet<>(graph.traversal().V().temporalIntersects(late).values("name").toList());
                } finally {
                    graph.tx().rollback();
                }
            }).get(5, TimeUnit.SECONDS);
            assertEquals(new HashSet<>(java.util.Collections.singletonList("committed-late")), afterCommit);
        } finally {
            exec.shutdownNow();
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // C. DISTRIBUTED OLAP TEMPORAL PAGERANK VERTEX PROGRAM
    // ════════════════════════════════════════════════════════════════════════

    @Test
    public void shouldMatchOltpAndOlapTemporalPageRankExactly() {
        final TinkerGraph oltpGraph = buildTemporalPageRankGraph();
        final TinkerGraph olapGraph = buildTemporalPageRankGraph();

        // 1. Default normalized Temporal PageRank
        final Map<String, Double> oltpNorm = collectRanks(oltpGraph.traversal().V()
                .temporalPageRank()
                .with(TemporalPageRank.propertyName, "tpr"), "tpr");
        final Map<String, Double> olapNorm = collectRanks(olapGraph.traversal().withComputer().V()
                .temporalPageRank()
                .with(TemporalPageRank.propertyName, "tpr"), "tpr");

        assertEquals(oltpNorm.keySet(), olapNorm.keySet());
        for (final String name : oltpNorm.keySet()) {
            assertEquals("Normalized Temporal PageRank mismatch for " + name,
                    oltpNorm.get(name), olapNorm.get(name), 1e-12);
        }

        // 2. Unnormalized with custom alpha and beta=1.0
        final TinkerGraph oltpGraph2 = buildTemporalPageRankGraph();
        final TinkerGraph olapGraph2 = buildTemporalPageRankGraph();
        final Map<String, Double> oltpRaw = collectRanks(oltpGraph2.traversal().V()
                .temporalPageRank()
                .with(TemporalPageRank.alpha, 0.7d)
                .with(TemporalPageRank.beta, 1.0d)
                .with(TemporalPageRank.normalize, false)
                .with(TemporalPageRank.propertyName, "rawTpr"), "rawTpr");
        final Map<String, Double> olapRaw = collectRanks(olapGraph2.traversal().withComputer().V()
                .temporalPageRank()
                .with(TemporalPageRank.alpha, 0.7d)
                .with(TemporalPageRank.beta, 1.0d)
                .with(TemporalPageRank.normalize, false)
                .with(TemporalPageRank.propertyName, "rawTpr"), "rawTpr");

        assertEquals(oltpRaw.keySet(), olapRaw.keySet());
        for (final String name : oltpRaw.keySet()) {
            assertEquals("Unnormalized Temporal PageRank mismatch for " + name,
                    oltpRaw.get(name), olapRaw.get(name), 1e-12);
        }

        // 3. Bucketed Temporal PageRank with TemporalPageRank.bucketMillis
        final TinkerGraph oltpGraph3 = buildTemporalPageRankGraph();
        final TinkerGraph olapGraph3 = buildTemporalPageRankGraph();
        final Map<String, Double> oltpBucketed = collectRanks(oltpGraph3.traversal().V()
                .temporalPageRank()
                .with(TemporalPageRank.bucketMillis, 2000L)
                .with(TemporalPageRank.propertyName, "btpr"), "btpr");
        final Map<String, Double> olapBucketed = collectRanks(olapGraph3.traversal().withComputer().V()
                .temporalPageRank()
                .with(TemporalPageRank.bucketMillis, 2000L)
                .with(TemporalPageRank.propertyName, "btpr"), "btpr");

        assertEquals(oltpBucketed.keySet(), olapBucketed.keySet());
        for (final String name : oltpBucketed.keySet()) {
            assertEquals("Bucketed Temporal PageRank mismatch for " + name,
                    oltpBucketed.get(name), olapBucketed.get(name), 1e-12);
        }
    }

    @Test
    public void shouldMatchOltpAndOlapTemporalPageRankInWindowAndScopedSubgraph() {
        // 1. Window clipping: edge a->b [1000, 3000) clipped to [1500, 2500), future edges excluded
        final TinkerGraph oltpWinGraph = buildTemporalPageRankGraph();
        final TinkerGraph olapWinGraph = buildTemporalPageRankGraph();

        final Map<String, Double> oltpWin = collectRanks(oltpWinGraph.traversal().V()
                .window(1500L, 4500L)
                .temporalPageRank()
                .with(TemporalPageRank.propertyName, "wtpr"), "wtpr");
        final Map<String, Double> olapWin = collectRanks(olapWinGraph.traversal().withComputer().V()
                .window(1500L, 4500L)
                .temporalPageRank()
                .with(TemporalPageRank.propertyName, "wtpr"), "wtpr");

        assertEquals(oltpWin.keySet(), olapWin.keySet());
        for (final String name : oltpWin.keySet()) {
            assertEquals("Windowed Temporal PageRank mismatch for " + name,
                    oltpWin.get(name), olapWin.get(name), 1e-12);
        }

        // 2. Scoped subgraph via has("group", "A")
        final TinkerGraph oltpScopeGraph = buildTemporalPageRankGraph();
        final TinkerGraph olapScopeGraph = buildTemporalPageRankGraph();

        final Map<String, Double> oltpScoped = collectRanks(oltpScopeGraph.traversal().V()
                .has("group", "A")
                .temporalPageRank()
                .with(TemporalPageRank.propertyName, "stpr"), "stpr");
        final Map<String, Double> olapScoped = collectRanks(olapScopeGraph.traversal().withComputer().V()
                .has("group", "A")
                .temporalPageRank()
                .with(TemporalPageRank.propertyName, "stpr"), "stpr");

        assertEquals(oltpScoped.keySet(), olapScoped.keySet());
        for (final String name : oltpScoped.keySet()) {
            assertEquals("Scoped Temporal PageRank mismatch for " + name,
                    oltpScoped.get(name), olapScoped.get(name), 1e-12);
        }
    }

    @Test
    public void shouldSupportStandaloneTemporalPageRankVertexProgramBucketingAndGryoPayloads() throws Exception {
        // Standalone execution + bucketing
        final TinkerGraph graph = buildTemporalPageRankGraph();
        final ComputerResult result = graph.compute().program(
                TemporalPageRankVertexProgram.build()
                        .alpha(0.85d)
                        .beta(0.5d)
                        .normalize(true)
                        .bucketMillis(500L)
                        .property("standaloneTpr")
                        .create(graph)).submit().get();

        double sum = 0.0d;
        int count = 0;
        final List<Vertex> vertices = new ArrayList<>();
        result.graph().vertices().forEachRemaining(vertices::add);
        for (final Vertex v : vertices) {
            final double rank = v.<Double>value("standaloneTpr");
            assertTrue(rank >= 0.0d);
            sum += rank;
            count++;
        }
        assertEquals(5, count);
        assertEquals(1.0d, sum, 1e-9);

        // Edge-free graph produces 0.0 on all vertices without dividing by zero
        final TinkerGraph emptyEdges = TinkerGraph.open();
        emptyEdges.traversal().addV("node").property("name", "solo").next();
        final List<Object> soloRanks = emptyEdges.traversal().withComputer().V()
                .temporalPageRank().values(TemporalPageRankVertexProgram.PAGE_RANK).toList();
        assertEquals(1, soloRanks.size());
        assertEquals(0.0d, ((Number) soloRanks.get(0)).doubleValue(), 1e-12);

        // Lifetime.EMPTY activeWindow must stay EMPTY (not become null/unbounded) in standalone OLAP execution
        final TinkerGraph emptyWinGraph = buildTemporalPageRankGraph();
        final ComputerResult emptyWinRes = emptyWinGraph.compute().program(
                TemporalPageRankVertexProgram.build()
                        .activeWindow(Lifetime.EMPTY)
                        .property("emptyWinTpr")
                        .create(emptyWinGraph)).submit().get();
        emptyWinRes.graph().vertices().forEachRemaining(v ->
                assertEquals(0.0d, v.<Double>value("emptyWinTpr"), 1e-12));

        // Semi-bounded (-inf, 2000) edge starting at Long.MIN_VALUE with bucketMillis=500 must NOT overflow
        // epoch ordering: u->v (-inf, 2000) must execute BEFORE v->w [2000, 3000) and transfer active mass!
        final TinkerGraph semiOltp = TinkerGraph.open();
        final TinkerGraph semiOlap = TinkerGraph.open();
        for (final TinkerGraph sg : new TinkerGraph[]{semiOltp, semiOlap}) {
            final GraphTraversalSource sgs = sg.traversal();
            final Vertex su = sgs.addV("node").property("name", "u").next();
            final Vertex sv = sgs.addV("node").property("name", "v").next();
            final Vertex sw = sgs.addV("node").property("name", "w").next();
            sgs.addE("contact").from(su).to(sv).property(Lifetime.END_TIME, 2000L).next(); // [Long.MIN_VALUE, 2000)
            sgs.addE("contact").from(sv).to(sw).lifetime(2000L, 3000L).next();
        }
        final Map<String, Double> semiOltpRanks = collectRanks(semiOltp.traversal().V()
                .temporalPageRank().with(TemporalPageRank.propertyName, "st"), "st");
        final Map<String, Double> semiOlapRanks = collectRanks(semiOlap.traversal().withComputer().V()
                .temporalPageRank()
                .with(TemporalPageRank.bucketMillis, 500L)
                .with(TemporalPageRank.propertyName, "st"), "st");
        assertEquals(semiOltpRanks.keySet(), semiOlapRanks.keySet());
        for (final String name : semiOltpRanks.keySet()) {
            assertEquals("Semi-bounded Long.MIN_VALUE bucketMillis mismatch for " + name,
                    semiOltpRanks.get(name), semiOlapRanks.get(name), 1e-12);
        }

        // Simultaneous zero-duration point edges [t, t] (including self-loop and atTime snapshot) must be
        // order-independent across vertices and match OLTP == OLAP to 1e-12!
        final TinkerGraph pointOltp = TinkerGraph.open();
        final TinkerGraph pointOlap = TinkerGraph.open();
        for (final TinkerGraph pg : new TinkerGraph[]{pointOltp, pointOlap}) {
            final GraphTraversalSource pgs = pg.traversal();
            final Vertex pa = pgs.addV("node").property("name", "a").next();
            final Vertex pb = pgs.addV("node").property("name", "b").next();
            final Vertex pc = pgs.addV("node").property("name", "c").next();
            pgs.addE("contact").from(pa).to(pb).lifetime(1000L, 1000L).next();
            pgs.addE("contact").from(pb).to(pb).lifetime(1000L, 1000L).next();
            pgs.addE("contact").from(pb).to(pc).lifetime(1000L, 1000L).next();
            pgs.addE("contact").from(pb).to(pc).lifetime(2000L, 3000L).next();
        }
        final Map<String, Double> pointOltpRanks = collectRanks(pointOltp.traversal().V()
                .temporalPageRank().with(TemporalPageRank.propertyName, "pt"), "pt");
        final Map<String, Double> pointOlapRanks = collectRanks(pointOlap.traversal().withComputer().V()
                .temporalPageRank().with(TemporalPageRank.propertyName, "pt"), "pt");
        assertEquals(pointOltpRanks.keySet(), pointOlapRanks.keySet());
        for (final String name : pointOltpRanks.keySet()) {
            assertEquals("Simultaneous point-interval [t, t] OLTP/OLAP mismatch for " + name,
                    pointOltpRanks.get(name), pointOlapRanks.get(name), 1e-12);
        }

        // Custom Lifetime property overwritten with a non-Lifetime value must evict stale IntervalTree entry on commit
        final TinkerTransactionGraph customIdxGraph = TinkerTransactionGraph.open();
        customIdxGraph.createIndex("span", Vertex.class);
        final Vertex cv = customIdxGraph.traversal().addV("item")
                .property("span", Lifetime.from(1000L, 2000L)).next();
        customIdxGraph.tx().commit();
        assertEquals(1, customIdxGraph.traversal().V()
                .has("span", TemporalP.intersects(Lifetime.from(1500L, 2500L))).toList().size());
        customIdxGraph.traversal().V(cv.id()).property("span", "not-a-lifetime").iterate();
        customIdxGraph.tx().commit();
        assertEquals(0, customIdxGraph.traversal().V()
                .has("span", TemporalP.intersects(Lifetime.from(1500L, 2500L))).toList().size());

        // Overwriting custom Lifetime property BEFORE createIndex(...) mid-transaction must record txTemporal tombstone
        final Vertex cv2 = customIdxGraph.traversal().addV("item")
                .property("span2", Lifetime.from(1000L, 2000L)).next();
        customIdxGraph.tx().commit();
        customIdxGraph.traversal().V(cv2.id()).property("span2", "not-a-lifetime").iterate();
        customIdxGraph.createIndex("span2", Vertex.class);
        assertEquals(0, customIdxGraph.traversal().V()
                .has("span2", TemporalP.intersects(Lifetime.from(1500L, 2500L))).toList().size());
        customIdxGraph.tx().commit();
        assertEquals(0, customIdxGraph.traversal().V()
                .has("span2", TemporalP.intersects(Lifetime.from(1500L, 2500L))).toList().size());
        customIdxGraph.tx().rollback();

        // Gryo V3 round-trip verification of all BSP message & state payload types
        final GryoMapper mapper = GryoMapper.build().version(GryoVersion.V3_0).create();
        final GryoWriter writer = GryoWriter.build().mapper(mapper).create();
        final GryoReader reader = GryoReader.build().mapper(mapper).create();

        final Vertex refV = ReferenceFactory.detach(vertices.get(0));
        final Object[] payloads = new Object[]{
                Triplet.with(refV.id(), Lifetime.from(1000L, 2000L), null),
                Triplet.with(0.425d, 0.2125d, 3000L),
                Triplet.with(1000L, 2000L, refV),
                Pair.with(2000L, 0.2125d)
        };
        for (final Object payload : payloads) {
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            writer.writeObject(out, payload);
            final Object read = reader.readObject(new ByteArrayInputStream(out.toByteArray()), Object.class);
            assertEquals(payload, read);
        }
    }

    @Test
    public void shouldSupportWherePredicateStepByModulatorWithLiteralTemporalP() {
        final TinkerGraph graph = TinkerGraph.open();
        final GraphTraversalSource g = graph.traversal();

        final Vertex a = g.addV("item").property("name", "a").property("span", Lifetime.from(1000L, 2000L)).next();
        final Vertex b = g.addV("item").property("name", "b").property("span", Lifetime.from(1500L, 2500L)).next();
        final Vertex c = g.addV("item").property("name", "c").property("span", Lifetime.from(3000L, 4000L)).next();
        g.addE("rel").from(a).to(b).next();
        g.addE("rel").from(a).to(c).next();

        // Single by("span") with literal Lifetime RHS must not run by("span") on the Lifetime literal
        final List<String> overlapping = g.V()
                .where(TemporalP.overlaps(Lifetime.from(1500L, 2500L))).by("span")
                .<String>values("name")
                .toList();
        assertEquals(Collections.singletonList("a"), overlapping);

        // Composed TemporalP + label predicate with two by() modulators
        @SuppressWarnings({"unchecked", "rawtypes"})
        final org.apache.tinkerpop.gremlin.process.traversal.P<String> composedPred =
                (org.apache.tinkerpop.gremlin.process.traversal.P) TemporalP.overlaps(Lifetime.from(1500L, 2500L))
                        .and(org.apache.tinkerpop.gremlin.process.traversal.P.neq("y"));
        final List<String> composed = g.V().as("x").out("rel").as("y")
                .where("x", composedPred)
                .by("span").by("span")
                .select("y").<String>values("name")
                .toList();
        assertEquals(new HashSet<>(Arrays.asList("b", "c")), new HashSet<>(composed));

        // Literal Element RHS is still modulated by by("span")
        final List<String> vsElement = g.V()
                .where(TemporalP.overlaps(b)).by("span")
                .<String>values("name")
                .toList();
        assertEquals(Collections.singletonList("a"), vsElement);
    }

    @Test
    public void shouldRejectCustomDistanceOnTemporalShortestPath() {
        final TinkerGraph graph = TinkerGraph.open();
        final GraphTraversalSource g = graph.traversal();
        final Vertex a = g.addV("node").property("name", "a").next();
        final Vertex b = g.addV("node").property("name", "b").next();
        g.addE("link").from(a).to(b).property("weight", 1).lifetime(1000L, 2000L).next();

        try {
            g.withComputer().V().has("name", "a")
                    .temporalShortestPath()
                    .with(org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.ShortestPath.distance, "weight")
                    .toList();
            fail("Expected IllegalArgumentException for custom distance on temporalShortestPath()");
        } catch (final IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("maxDistance"));
        }

        try {
            graph.compute().program(
                    org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalShortestPathVertexProgram.build()
                            .distanceProperty("weight")
                            .create(graph)).submit().get();
            fail("Expected IllegalStateException wrapping IllegalArgumentException for custom distanceProperty");
        } catch (final IllegalStateException expected) {
            assertTrue(expected.getCause() instanceof IllegalArgumentException);
            assertTrue(expected.getMessage().contains("maxDistance"));
        } catch (final Exception other) {
            fail("Expected IllegalStateException, got: " + other);
        }
    }

    private static void createVertexIndex(final AbstractTinkerGraph graph, final String key) {
        if (graph instanceof TinkerGraph) {
            ((TinkerGraph) graph).createIndex(key, Vertex.class);
        } else if (graph instanceof TinkerTransactionGraph) {
            ((TinkerTransactionGraph) graph).createIndex(key, Vertex.class);
        }
    }

    @Test
    public void shouldIndexNonLifetimeTemporalTypesOnCustomKey() {
        for (final AbstractTinkerGraph graph : new AbstractTinkerGraph[]{TinkerGraph.open(), TinkerTransactionGraph.open()}) {
            createVertexIndex(graph, "eventTime");
            final GraphTraversalSource g = graph.traversal();

            g.addV("event").property("name", "dateV").property("eventTime", new Date(1500L)).next();
            g.addV("event").property("name", "instantV").property("eventTime", Instant.ofEpochMilli(2500L)).next();
            g.addV("event").property("name", "longV").property("eventTime", 3500L).next();
            g.addV("event").property("name", "intervalV").property("eventTime", new Lifetime.Interval(4000L, 5000L)).next();
            g.addV("event").property("name", "isoV").property("eventTime", "1970-01-01T00:00:05.500Z").next();

            if (graph.features().graph().supportsTransactions()) {
                assertEquals(new HashSet<>(Arrays.asList("dateV", "instantV")),
                        new HashSet<>(g.V().has("eventTime", TemporalP.intersects(Lifetime.from(1000L, 3000L))).values("name").toList()));
                graph.tx().commit();
            }

            assertEquals(new HashSet<>(Arrays.asList("dateV", "instantV")),
                    new HashSet<>(g.V().has("eventTime", TemporalP.intersects(Lifetime.from(1000L, 3000L))).values("name").toList()));
            assertEquals(new HashSet<>(Arrays.asList("longV", "intervalV", "isoV")),
                    new HashSet<>(g.V().has("eventTime", TemporalP.intersects(Lifetime.from(3000L, 6000L))).values("name").toList()));

            if (graph.features().graph().supportsTransactions()) {
                graph.tx().rollback();
            }
        }
    }

    @Test
    public void shouldSupportMultiValuedCustomIndexedTemporalProperties() {
        for (final AbstractTinkerGraph graph : new AbstractTinkerGraph[]{TinkerGraph.open(), TinkerTransactionGraph.open()}) {
            createVertexIndex(graph, "periods");
            final GraphTraversalSource g = graph.traversal();
            final boolean isTx = graph.features().graph().supportsTransactions();

            final Vertex v = g.addV("shift").property("name", "w1")
                    .property(VertexProperty.Cardinality.list, "periods", Lifetime.from(1000L, 2000L))
                    .property(VertexProperty.Cardinality.list, "periods", Lifetime.from(3000L, 4000L))
                    .next();
            if (isTx) {
                graph.tx().commit();
            }

            assertEquals(Collections.singletonList("w1"),
                    g.V().has("periods", TemporalP.intersects(Lifetime.from(1500L, 1800L))).<String>values("name").toList());
            assertEquals(Collections.singletonList("w1"),
                    g.V().has("periods", TemporalP.intersects(Lifetime.from(3500L, 3800L))).<String>values("name").toList());

            // Adding a non-temporal string to Cardinality.list must preserve both indexed Lifetimes
            g.V(v.id()).property(VertexProperty.Cardinality.list, "periods", "non-temporal-note").iterate();
            assertEquals(Collections.singletonList("w1"),
                    g.V().has("periods", TemporalP.intersects(Lifetime.from(1500L, 1800L))).<String>values("name").toList());
            assertEquals(Collections.singletonList("w1"),
                    g.V().has("periods", TemporalP.intersects(Lifetime.from(3500L, 3800L))).<String>values("name").toList());
            if (isTx) {
                graph.tx().commit();
                assertEquals(Collections.singletonList("w1"),
                        g.V().has("periods", TemporalP.intersects(Lifetime.from(1500L, 1800L))).<String>values("name").toList());
                assertEquals(Collections.singletonList("w1"),
                        g.V().has("periods", TemporalP.intersects(Lifetime.from(3500L, 3800L))).<String>values("name").toList());
            }

            // Removing one Lifetime from Cardinality.list must evict only that Lifetime and keep the remaining one
            g.V(v.id()).properties("periods").hasValue(Lifetime.from(1000L, 2000L)).drop().iterate();
            assertTrue(g.V().has("periods", TemporalP.intersects(Lifetime.from(1500L, 1800L))).toList().isEmpty());
            assertEquals(Collections.singletonList("w1"),
                    g.V().has("periods", TemporalP.intersects(Lifetime.from(3500L, 3800L))).<String>values("name").toList());
            if (isTx) {
                graph.tx().commit();
                assertTrue(g.V().has("periods", TemporalP.intersects(Lifetime.from(1500L, 1800L))).toList().isEmpty());
                assertEquals(Collections.singletonList("w1"),
                        g.V().has("periods", TemporalP.intersects(Lifetime.from(3500L, 3800L))).<String>values("name").toList());
                graph.tx().rollback();
            }
        }
    }

    @Test
    public void shouldPopulateTxIndexOnMidTransactionCreateIndexForTemporalIntervals() {
        final TinkerTransactionGraph graph = TinkerTransactionGraph.open();
        final GraphTraversalSource g = graph.traversal();

        g.addV("person").property("name", "committed").lifetime(500L, 900L).next();
        graph.tx().commit();

        // Uncommitted draft in new transaction before createIndex
        g.addV("person").property("name", "draft").lifetime(1000L, 2000L).next();
        graph.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);

        // Compare.eq lookup on "temporalIntervals" must find the uncommitted draft in the same transaction
        assertEquals(Collections.singletonList("draft"),
                g.V().has(Lifetime.TEMPORAL_INTERVALS, "1000:2000").<String>values("name").toList());
        assertEquals(Collections.singletonList("draft"),
                g.V().temporalOverlaps(Lifetime.from(1500L, 2500L)).<String>values("name").toList());

        graph.tx().commit();
        assertEquals(Collections.singletonList("draft"),
                g.V().has(Lifetime.TEMPORAL_INTERVALS, "1000:2000").<String>values("name").toList());
        graph.tx().rollback();
    }

    @Test
    public void shouldCleanlyRollbackWhenMalformedTemporalIntervalsFailsDuringCommit() {
        final TinkerTransactionGraph graph = TinkerTransactionGraph.open();
        final GraphTraversalSource g = graph.traversal();

        final Vertex v1 = g.addV("person").property("name", "v1").lifetime(1000L, 2000L).next();
        graph.tx().commit();

        g.V(v1.id()).property("name", "v1-corrupt").property(Lifetime.TEMPORAL_INTERVALS, "malformed-interval").iterate();
        try {
            graph.tx().commit();
            fail("Expected IllegalArgumentException during commit of malformed temporalIntervals");
        } catch (final IllegalArgumentException expected) {
            // doCommit() must have rolled back and closed the transaction cleanly
        }

        assertFalse(graph.tx().isOpen());
        assertEquals("v1", g.V(v1.id()).values("name").next());
        assertEquals(Lifetime.from(1000L, 2000L), Lifetime.fromProperties(g.V(v1.id()).next()));

        // Subsequent transaction on the same thread must commit cleanly without stale container state
        g.V(v1.id()).property("name", "v1-updated").lifetime(1000L, 3000L).iterate();
        graph.tx().commit();
        assertEquals("v1-updated", g.V(v1.id()).values("name").next());
        assertEquals(Lifetime.from(1000L, 3000L), Lifetime.fromProperties(g.V(v1.id()).next()));
        graph.tx().rollback();
    }

    @Test
    public void shouldAllowSequentialStartTimeThenEndTimeShiftWhenTemporalIntervalsIsIndexed() {
        for (final AbstractTinkerGraph graph : new AbstractTinkerGraph[]{TinkerGraph.open(), TinkerTransactionGraph.open()}) {
            createVertexIndex(graph, Lifetime.TEMPORAL_INTERVALS);
            final GraphTraversalSource g = graph.traversal();
            final boolean isTx = graph.features().graph().supportsTransactions();

            final Vertex v = g.addV("event").property("name", "e1")
                    .property(Lifetime.START_TIME, 1000L)
                    .property(Lifetime.END_TIME, 2000L)
                    .next();
            if (isTx) {
                graph.tx().commit();
            }

            // Shift [1000, 2000) -> [3000, 4000) sequentially via startTime first (transiently 3000 > 2000), then endTime
            g.V(v.id()).property(Lifetime.START_TIME, 3000L).iterate();
            g.V(v.id()).property(Lifetime.END_TIME, 4000L).iterate();

            assertTrue(g.V().temporalIntersects(Lifetime.from(1000L, 2000L)).toList().isEmpty());
            assertEquals(Collections.singletonList("e1"),
                    g.V().temporalIntersects(Lifetime.from(3000L, 4000L)).<String>values("name").toList());

            if (isTx) {
                graph.tx().commit();
                assertTrue(g.V().temporalIntersects(Lifetime.from(1000L, 2000L)).toList().isEmpty());
                assertEquals(Collections.singletonList("e1"),
                        g.V().temporalIntersects(Lifetime.from(3000L, 4000L)).<String>values("name").toList());
                graph.tx().rollback();
            }
        }
    }

    @Test
    public void shouldSupportOlapTemporalPageRankAfterBarrierAndVertexIdScopingAndEmptyWindow() {
        // 1. OLAP temporalPageRank() after a barrier step: V().order().by("name").limit(2).temporalPageRank()
        final TinkerGraph oltpBarrierGraph = buildTemporalPageRankGraph();
        final TinkerGraph olapBarrierGraph = buildTemporalPageRankGraph();
        final Map<String, Double> oltpBarrier = collectRanks(oltpBarrierGraph.traversal().V()
                .order().by("name").limit(2)
                .temporalPageRank()
                .with(TemporalPageRank.propertyName, "btpr"), "btpr");
        final Map<String, Double> olapBarrier = collectRanks(olapBarrierGraph.traversal().withComputer().V()
                .order().by("name").limit(2)
                .temporalPageRank()
                .with(TemporalPageRank.propertyName, "btpr"), "btpr");
        assertEquals(oltpBarrier.keySet(), olapBarrier.keySet());
        for (final String name : oltpBarrier.keySet()) {
            assertEquals("Barrier-scoped Temporal PageRank mismatch for " + name,
                    oltpBarrier.get(name), olapBarrier.get(name), 1e-12);
        }

        // 2. V(v1, v2).temporalPageRank() subgraph scoping parity between OLTP and OLAP
        final TinkerGraph oltpIdGraph = buildTemporalPageRankGraph();
        final TinkerGraph olapIdGraph = buildTemporalPageRankGraph();
        final Object oltpA = oltpIdGraph.traversal().V().has("name", "a").id().next();
        final Object oltpB = oltpIdGraph.traversal().V().has("name", "b").id().next();
        final Object olapA = olapIdGraph.traversal().V().has("name", "a").id().next();
        final Object olapB = olapIdGraph.traversal().V().has("name", "b").id().next();
        final Map<String, Double> oltpById = collectRanks(oltpIdGraph.traversal().V(oltpA, oltpB)
                .temporalPageRank()
                .with(TemporalPageRank.propertyName, "idtpr"), "idtpr");
        final Map<String, Double> olapById = collectRanks(olapIdGraph.traversal().withComputer().V(olapA, olapB)
                .temporalPageRank()
                .with(TemporalPageRank.propertyName, "idtpr"), "idtpr");
        assertEquals(new HashSet<>(Arrays.asList("a", "b")), olapById.keySet());
        assertEquals(oltpById.keySet(), olapById.keySet());
        for (final String name : oltpById.keySet()) {
            assertEquals("ID-scoped Temporal PageRank mismatch for " + name,
                    oltpById.get(name), olapById.get(name), 1e-12);
        }

        // 3. g.withComputer().V().window(Lifetime.EMPTY) with untimed vertices must return empty
        final TinkerGraph untimedGraph = TinkerGraph.open();
        final Vertex u1 = untimedGraph.traversal().addV("node").property("name", "u1").next();
        final Vertex u2 = untimedGraph.traversal().addV("node").property("name", "u2").next();
        untimedGraph.traversal().addE("link").from(u1).to(u2).next();
        assertTrue(untimedGraph.traversal().V().window(Lifetime.EMPTY).toList().isEmpty());
        assertTrue(untimedGraph.traversal().withComputer().V().window(Lifetime.EMPTY).toList().isEmpty());
        assertTrue(untimedGraph.traversal().withComputer().V().window(Lifetime.EMPTY).temporalPageRank().toList().isEmpty());
    }

    private static TinkerGraph buildTemporalPageRankGraph() {
        final TinkerGraph graph = TinkerGraph.open();
        final GraphTraversalSource g = graph.traversal();

        final Vertex a = g.addV("node").property("name", "a").property("group", "A").lifetime(1000L, 9000L).next();
        final Vertex b = g.addV("node").property("name", "b").property("group", "A").lifetime(1000L, 9000L).next();
        final Vertex c = g.addV("node").property("name", "c").property("group", "A").lifetime(1000L, 9000L).next();
        final Vertex d = g.addV("node").property("name", "d").property("group", "B").lifetime(2000L, 8000L).next();
        final Vertex isolated = g.addV("node").property("name", "iso").property("group", "A").lifetime(1000L, 9000L).next();

        // Multi-interval edge a->b, simultaneous start timestamps (a->b and a->c at 1000), causal chain a->b->c->d, self-loop b->b
        g.addE("contact").from(a).to(b).lifetime(1000L, 2000L).addInterval(5000L, 6000L).next();
        g.addE("contact").from(a).to(c).lifetime(1000L, 2500L).next();
        g.addE("contact").from(b).to(c).lifetime(2000L, 3000L).next();
        g.addE("contact").from(b).to(b).lifetime(3000L, 3500L).next();
        g.addE("contact").from(c).to(d).lifetime(3500L, 4500L).next();
        g.addE("contact").from(d).to(a).lifetime(6000L, 7000L).next();

        // keep isolated referenced cleanly
        assertNotNull(isolated);
        return graph;
    }

    @Test
    public void shouldSupportMatchWithLiteralTemporalPAndDeterministicShortestPathAndPostOlapWindow() {
        // 1. match(...).where(TemporalP.overlaps(literalLifetime)) must not drop null sentinel in WherePredicateStep
        final TinkerGraph matchGraph = TinkerGraph.open();
        final GraphTraversalSource mg = matchGraph.traversal();
        final Vertex m1 = mg.addV("item").property("name", "m1").lifetime(1000L, 2000L).next();
        final Vertex m2 = mg.addV("item").property("name", "m2").lifetime(1500L, 2500L).next();
        mg.addE("links").from(m1).to(m2).lifetime(1500L, 1800L).next();
        final List<Object> matched = mg.V().match(
                org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.as("a").out("links").as("b"),
                org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.as("b").where(TemporalP.overlaps(Lifetime.from(1600L, 3000L)))
        ).select("b").values("name").toList();
        assertEquals(Collections.singletonList("m2"), matched);

        final List<Object> matchedFolded = mg.V().match(
                org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.as("a").out("links").as("b")
        ).where("b", TemporalP.overlaps(Lifetime.from(1600L, 3000L))).select("b").values("name").toList();
        assertEquals(Collections.singletonList("m2"), matchedFolded);

        // 2. TemporalShortestPathVertexProgram EARLIEST_DEPARTURE with two tied-causal-time intermediate paths
        final TinkerGraph spGraph = TinkerGraph.open();
        final GraphTraversalSource sg = spGraph.traversal();
        final Vertex a = sg.addV("node").property("name", "A").next();
        final Vertex b = sg.addV("node").property("name", "B").next();
        final Vertex x = sg.addV("node").property("name", "X").next();
        final Vertex y = sg.addV("node").property("name", "Y").next();
        final Vertex c = sg.addV("node").property("name", "C").next();
        sg.addE("e").from(a).to(b).lifetime(100L, 500L).next();
        sg.addE("e").from(a).to(x).lifetime(110L, 120L).next();
        sg.addE("e").from(x).to(b).lifetime(120L, 200L).next();
        sg.addE("e").from(a).to(y).lifetime(115L, 130L).next();
        sg.addE("e").from(y).to(b).lifetime(130L, 200L).next();
        sg.addE("e").from(b).to(c).lifetime(250L, 300L).next();

        final List<org.apache.tinkerpop.gremlin.process.traversal.Path> pathsToC = sg.withComputer().V(a.id())
                .temporalShortestPath(org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalPathTarget.EARLIEST_DEPARTURE, 0L)
                .with(org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalShortestPathVertexProgram.EDGE_TRAVERSAL,
                        org.apache.tinkerpop.gremlin.structure.Direction.OUT)
                .with(org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalShortestPathVertexProgram.TARGET_VERTEX_FILTER,
                        org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.has("name", "C"))
                .toList();
        assertEquals("Both tied-causal-time paths [A,X,B,C] and [A,Y,B,C] must be found", 2, pathsToC.size());

        // 3. TemporalGraphViewStrategy preserves active window on trailing TraversalVertexProgramStep after OLAP step
        final TinkerGraph postOlapGraph = TinkerGraph.open();
        final GraphTraversalSource pg = postOlapGraph.traversal();
        final Vertex p1 = pg.addV("person").property("name", "p1").lifetime(1000L, 5000L).next();
        final Vertex p2 = pg.addV("person").property("name", "p2").lifetime(1000L, 5000L).next();
        final Vertex p3 = pg.addV("person").property("name", "p3").lifetime(1000L, 5000L).next();
        pg.addE("knows").from(p1).to(p2).lifetime(1000L, 2000L).next();
        pg.addE("knows").from(p1).to(p3).lifetime(3000L, 4000L).next();
        final List<Object> postOlapNeighbors = pg.withComputer().V()
                .window(1000L, 2000L)
                .temporalPageRank()
                .out("knows")
                .values("name")
                .toList();
        assertEquals(Collections.singletonList("p2"), postOlapNeighbors);
    }

    @Test
    public void shouldCloneIndexedLookupElementsAndPreserveRollbackAndWriteSkewIsolation() throws Exception {
        // Regression test for T1: indexed Compare.eq lookup must return a transaction-local clone
        final TinkerTransactionGraph graph = TinkerTransactionGraph.open();
        graph.createIndex("name", Vertex.class);
        graph.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
        final GraphTraversalSource g = graph.traversal();

        final Vertex v1 = g.addV("person").property(org.apache.tinkerpop.gremlin.structure.T.id, "v1")
                .property("name", "alice").lifetime(0L, 1000L).next();
        final Vertex v2 = g.addV("person").property(org.apache.tinkerpop.gremlin.structure.T.id, "v2")
                .property("name", "bob").lifetime(0L, 1000L).next();
        graph.tx().commit();

        // 1. Mutating lifetime after indexed has("name", "alice") and rolling back must NOT mutate committed state
        g.V().has("name", "alice").lifetime(3000L, 4000L).iterate();
        // Same-tx read via indexed property must still see the modified draft
        assertEquals(Lifetime.from(3000L, 4000L), Lifetime.fromProperties(g.V().has("name", "alice").next()));
        graph.tx().rollback();

        assertEquals(Lifetime.from(0L, 1000L), Lifetime.fromProperties(g.V("v1").next()));
        assertEquals(1, g.V().has("name", "alice").temporalIntersects(Lifetime.from(0L, 1000L)).toList().size());
        assertEquals(0, g.V().temporalIntersects(Lifetime.from(3000L, 4000L)).toList().size());
        graph.tx().rollback();

        // 2. Concurrent write-skew via indexed has("name", "alice") narrowing vs edge widening must still conflict
        final Edge e = g.addE("knows").from(g.V("v1").next()).to(g.V("v2").next()).lifetime(200L, 400L).next();
        graph.tx().commit();
        final CountDownLatch bothMutated = new CountDownLatch(2);
        final CountDownLatch tx1Committed = new CountDownLatch(1);
        final AtomicReference<Throwable> tx2Error = new AtomicReference<>();
        final ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            final Future<?> f1 = exec.submit(() -> {
                try {
                    graph.traversal().V().has("name", "alice").lifetime(0L, 500L).iterate();
                    bothMutated.countDown();
                    bothMutated.await(5, TimeUnit.SECONDS);
                    graph.tx().commit();
                } catch (final InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } finally {
                    tx1Committed.countDown();
                }
            });
            final Future<?> f2 = exec.submit(() -> {
                try {
                    graph.traversal().E(e.id()).lifetime(200L, 800L).iterate();
                    bothMutated.countDown();
                    bothMutated.await(5, TimeUnit.SECONDS);
                    tx1Committed.await(5, TimeUnit.SECONDS);
                    graph.tx().commit();
                } catch (final Throwable t) {
                    tx2Error.set(t);
                    graph.tx().rollback();
                }
            });
            f1.get(10, TimeUnit.SECONDS);
            f2.get(10, TimeUnit.SECONDS);
        } finally {
            exec.shutdownNow();
        }
        assertTrue("Expected TransactionException on indexed write-skew, got: " + tx2Error.get(),
                tx2Error.get() instanceof TransactionException);
    }

    @Test
    public void shouldReleaseReadContainersAndAllowDeletedIdReuseAcrossAndWithinTransactions() {
        // Regression test for T2: read-only elements must release usesInTransactions so deleted IDs can be reused
        final TinkerTransactionGraph graph = TinkerTransactionGraph.open();
        graph.createIndex("name", Vertex.class);
        graph.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
        final GraphTraversalSource g = graph.traversal();

        // Tx1: create "v1"
        g.addV("person").property(org.apache.tinkerpop.gremlin.structure.T.id, "v1")
                .property("name", "old").lifetime(0L, 1000L).next();
        graph.tx().commit();

        // Tx2: read "v1" via both V("v1") and temporal index, then commit read-only tx
        assertEquals("old", g.V("v1").values("name").next());
        assertEquals(1, g.V().temporalIntersects(Lifetime.from(100L, 200L)).toList().size());
        graph.tx().commit();

        // Tx3: drop "v1" and commit
        g.V("v1").drop().iterate();
        graph.tx().commit();

        // Tx4: re-adding "v1" must succeed without spurious TransactionException
        g.addV("person").property(org.apache.tinkerpop.gremlin.structure.T.id, "v1")
                .property("name", "reused").lifetime(2000L, 3000L).next();
        graph.tx().commit();
        assertEquals("reused", g.V("v1").values("name").next());
        assertEquals(0, g.V().has("name", "old").toList().size());
        assertEquals(1, g.V().temporalIntersects(Lifetime.from(2500L, 2600L)).toList().size());
        graph.tx().commit();

        // Tx5: drop "v1" and re-add "v1" within the SAME transaction
        g.V("v1").drop().iterate();
        g.addV("person").property(org.apache.tinkerpop.gremlin.structure.T.id, "v1")
                .property("name", "sameTx").lifetime(5000L, 6000L).next();
        assertEquals("sameTx", g.V("v1").values("name").next());
        assertEquals(1, g.V().has("name", "sameTx").toList().size());
        assertEquals(0, g.V().has("name", "reused").toList().size());
        assertEquals(1, g.V().temporalIntersects(Lifetime.from(5100L, 5200L)).toList().size());
        graph.tx().commit();

        assertEquals("sameTx", g.V("v1").values("name").next());
        assertEquals(Lifetime.from(5000L, 6000L), Lifetime.fromProperties(g.V("v1").next()));
        graph.tx().rollback();
    }

    @Test
    public void shouldTranslatePointInstantsBigIntegerBoundsAndImportLifetimeMode() {
        // Regression test for G1, G3 (Java side), and G4
        final TinkerGraph graph = TinkerGraph.open();
        final GraphTraversalSource g = graph.traversal();
        g.addV("event").property("name", "early").lifetime(100L, 200L).next();
        final Vertex a = g.addV("node").property("name", "A").next();
        final Vertex b = g.addV("node").property("name", "B").next();
        g.addE("links").from(a).to(b).lifetime(100L, 200L).next();

        final org.apache.tinkerpop.gremlin.jsr223.JavaTranslator<GraphTraversalSource, org.apache.tinkerpop.gremlin.process.traversal.Traversal.Admin<?, ?>> translator =
                org.apache.tinkerpop.gremlin.jsr223.JavaTranslator.of(g);

        // G1: Bytecode with Long/Date/String point instants on temporal* Allen steps
        final org.apache.tinkerpop.gremlin.process.traversal.Bytecode bcBefore = new org.apache.tinkerpop.gremlin.process.traversal.Bytecode();
        bcBefore.addStep("V");
        bcBefore.addStep("hasLabel", "event");
        bcBefore.addStep("temporalBefore", 500L);
        assertEquals(1, translator.translate(bcBefore).toList().size());

        assertEquals(1, g.V().hasLabel("event").temporalBefore(500L).toList().size());
        assertEquals(1, g.V().hasLabel("event").temporalAfter(50L).toList().size());
        assertEquals(1, g.V().hasLabel("event").temporalContains(150L).toList().size());
        assertEquals(1, g.V().hasLabel("event").temporalIntersects(new Date(150L)).toList().size());
        assertEquals(1, g.V().hasLabel("event").temporalDisjoint(Instant.ofEpochMilli(200L)).toList().size());

        // G3 (Java side): Bytecode sending BigInteger (as GraphBinary 0x23) for primitive long parameter
        final org.apache.tinkerpop.gremlin.process.traversal.Bytecode bcTbfs = new org.apache.tinkerpop.gremlin.process.traversal.Bytecode();
        bcTbfs.addStep("V", a.id());
        bcTbfs.addStep("tbfs",
                org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalPathTarget.EARLIEST_ARRIVAL,
                java.math.BigInteger.valueOf(Long.MIN_VALUE));
        final Map<?, ?> tbfsRes = (Map<?, ?>) translator.translate(bcTbfs).next();
        assertEquals(Long.valueOf(200L), tbfsRes.get(b));

        // TemporalPageRank.bucketMillis must reject overflowing BigInteger
        try {
            g.V().temporalPageRank()
                    .with(TemporalPageRank.bucketMillis, java.math.BigInteger.valueOf(Long.MAX_VALUE).add(java.math.BigInteger.ONE))
                    .toList();
            fail("Expected IllegalArgumentException for overflowing BigInteger bucketMillis");
        } catch (final IllegalArgumentException expected) {
            // expected
        }

        // G4: CoreImports must expose LifetimeStep and LifetimeStep.LifetimeMode
        assertTrue(org.apache.tinkerpop.gremlin.jsr223.CoreImports.getClassImports().contains(
                org.apache.tinkerpop.gremlin.process.traversal.step.map.LifetimeStep.LifetimeMode.class));
        assertTrue(org.apache.tinkerpop.gremlin.jsr223.CoreImports.getEnumImports().contains(
                org.apache.tinkerpop.gremlin.process.traversal.step.map.LifetimeStep.LifetimeMode.REPLACE));
    }

    @Test
    public void shouldPreventPhantomBookingWriteSkewSnapshotAnomaliesAndPreserveBeginSequence() throws Exception {
        // 1. T3.1: Calling tx().begin() on an already-open transaction must NOT advance txStartSequence
        final TinkerTransactionGraph beginGraph = TinkerTransactionGraph.open();
        final GraphTraversalSource bg = beginGraph.traversal();
        final Vertex bv1 = bg.addV("person").lifetime(0L, 1000L).next();
        final Vertex bv2 = bg.addV("person").lifetime(0L, 1000L).next();
        final Edge be = bg.addE("knows").from(bv1).to(bv2).lifetime(200L, 400L).next();
        beginGraph.tx().commit();

        // Open tx on current thread and narrow bv1 to [0, 500)
        bg.V(bv1.id()).lifetime(0L, 500L).iterate();
        final ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            // Concurrent tx widens incident edge be to [200, 800) and commits
            exec.submit(() -> {
                beginGraph.traversal().E(be.id()).lifetime(200L, 800L).iterate();
                beginGraph.tx().commit();
            }).get(5, TimeUnit.SECONDS);

            // Calling begin() on the already-open tx must NOT erase conflict visibility
            beginGraph.tx().begin();
            try {
                beginGraph.tx().commit();
                fail("Expected TransactionException after concurrent write-skew despite calling tx().begin()");
            } catch (final TransactionException expected) {
                // expected
            }

            // 2. T3.2: Phantom / booking write-skew prevention on overlapping windows vs non-conflicting disjoint windows
            final TinkerTransactionGraph bookingGraph = TinkerTransactionGraph.open();
            bookingGraph.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
            final Lifetime slotA = Lifetime.from(40L, 60L);
            final Lifetime slotB = Lifetime.from(500L, 600L);

            final CountDownLatch bothQueriedOverlap = new CountDownLatch(2);
            final java.util.concurrent.atomic.AtomicInteger overlapCommits = new java.util.concurrent.atomic.AtomicInteger(0);
            final java.util.concurrent.atomic.AtomicInteger overlapConflicts = new java.util.concurrent.atomic.AtomicInteger(0);
            final Future<?> o1 = exec.submit(() -> {
                try {
                    final GraphTraversalSource tg = bookingGraph.traversal();
                    assertTrue(tg.V().temporalIntersects(slotA).toList().isEmpty());
                    bothQueriedOverlap.countDown();
                    bothQueriedOverlap.await(5, TimeUnit.SECONDS);
                    tg.addV("booking").lifetime(40L, 60L).next();
                    bookingGraph.tx().commit();
                    overlapCommits.incrementAndGet();
                } catch (final TransactionException conflict) {
                    overlapConflicts.incrementAndGet();
                    bookingGraph.tx().rollback();
                } catch (final InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            });
            final Future<?> o2 = exec.submit(() -> {
                try {
                    final GraphTraversalSource tg = bookingGraph.traversal();
                    assertTrue(tg.V().temporalIntersects(slotA).toList().isEmpty());
                    bothQueriedOverlap.countDown();
                    bothQueriedOverlap.await(5, TimeUnit.SECONDS);
                    tg.addV("booking").lifetime(45L, 55L).next();
                    bookingGraph.tx().commit();
                    overlapCommits.incrementAndGet();
                } catch (final TransactionException conflict) {
                    overlapConflicts.incrementAndGet();
                    bookingGraph.tx().rollback();
                } catch (final InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            });
            o1.get(5, TimeUnit.SECONDS);
            o2.get(5, TimeUnit.SECONDS);
            assertEquals("Exactly one overlapping booking must commit", 1, overlapCommits.get());
            assertEquals("Second overlapping booking must abort on phantom write-skew", 1, overlapConflicts.get());

            // Disjoint windows [100, 200) and [500, 600) must BOTH commit without false-positive conflicts!
            final CountDownLatch bothQueriedDisjoint = new CountDownLatch(2);
            final Future<?> d1 = exec.submit(() -> {
                final GraphTraversalSource tg = bookingGraph.traversal();
                assertTrue(tg.V().temporalIntersects(Lifetime.from(100L, 200L)).toList().isEmpty());
                bothQueriedDisjoint.countDown();
                bothQueriedDisjoint.await(5, TimeUnit.SECONDS);
                tg.addV("booking").lifetime(100L, 200L).next();
                bookingGraph.tx().commit();
                return null;
            });
            final Future<?> d2 = exec.submit(() -> {
                final GraphTraversalSource tg = bookingGraph.traversal();
                assertTrue(tg.V().temporalIntersects(slotB).toList().isEmpty());
                bothQueriedDisjoint.countDown();
                bothQueriedDisjoint.await(5, TimeUnit.SECONDS);
                tg.addV("booking").lifetime(500L, 600L).next();
                bookingGraph.tx().commit();
                return null;
            });
            d1.get(5, TimeUnit.SECONDS);
            d2.get(5, TimeUnit.SECONDS);

            // 3. T3.3: Repeatable snapshot reads across getTemporal() within an open transaction
            final TinkerTransactionGraph snapGraph = TinkerTransactionGraph.open();
            snapGraph.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
            final GraphTraversalSource sg = snapGraph.traversal();
            final Vertex existing = sg.addV("event").property("name", "existing").lifetime(1000L, 2000L).next();
            snapGraph.tx().commit();

            // Open reader tx on main thread and read existing in [1000, 2000)
            assertEquals(java.util.Collections.singletonList("existing"),
                    sg.V().temporalIntersects(Lifetime.from(1000L, 2000L)).values("name").toList());

            // Concurrent writer adds phantom in [1000, 2000) AND moves existing to [8000, 9000)
            exec.submit(() -> {
                final GraphTraversalSource wg = snapGraph.traversal();
                wg.addV("event").property("name", "phantom").lifetime(1200L, 1800L).next();
                wg.V(existing.id()).lifetime(8000L, 9000L).iterate();
                snapGraph.tx().commit();
            }).get(5, TimeUnit.SECONDS);

            // Open reader tx must still see its repeatable snapshot: existing in [1000, 2000), no phantom, nothing in [8000, 9000)
            assertEquals(java.util.Collections.singletonList("existing"),
                    sg.V().temporalIntersects(Lifetime.from(1000L, 2000L)).values("name").toList());
            assertTrue(sg.V().temporalIntersects(Lifetime.from(8000L, 9000L)).toList().isEmpty());
            snapGraph.tx().rollback();

            // Fresh transaction now sees phantom in [1000, 2000) and existing in [8000, 9000)
            assertEquals(java.util.Collections.singletonList("phantom"),
                    sg.V().temporalIntersects(Lifetime.from(1000L, 2000L)).values("name").toList());
            assertEquals(java.util.Collections.singletonList("existing"),
                    sg.V().temporalIntersects(Lifetime.from(8000L, 9000L)).values("name").toList());
            snapGraph.tx().rollback();
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    public void shouldPersistOlapResultsOnTransactionalGraphCleanWorkerTransactionsAndPreserveVertexProperties() throws Exception {
        // 1. T4.1: OLAP ResultGraph.ORIGINAL + Persist.VERTEX_PROPERTIES on TinkerTransactionGraph must commit results
        // and clean up all worker/boss thread-local transactions (zero usesInTransactions leak)
        final TinkerTransactionGraph txGraph = TinkerTransactionGraph.open();
        final GraphTraversalSource txg = txGraph.traversal();
        final Vertex a = txg.addV("node").property(org.apache.tinkerpop.gremlin.structure.T.id, "nA")
                .property("name", "a").next();
        final Vertex b = txg.addV("node").property(org.apache.tinkerpop.gremlin.structure.T.id, "nB")
                .property("name", "b").next();
        txg.addE("links").from(a).to(b).lifetime(100L, 200L).next();
        txGraph.tx().commit();

        txGraph.compute()
                .result(org.apache.tinkerpop.gremlin.process.computer.GraphComputer.ResultGraph.ORIGINAL)
                .persist(org.apache.tinkerpop.gremlin.process.computer.GraphComputer.Persist.VERTEX_PROPERTIES)
                .program(TemporalPageRankVertexProgram.build().property("txOlapTpr").create(txGraph))
                .submit().get(10, TimeUnit.SECONDS);

        assertTrue("Persisted OLAP rank must be committed on TinkerTransactionGraph",
                txg.V("nB").values("txOlapTpr").hasNext());
        assertTrue(((Number) txg.V("nB").values("txOlapTpr").next()).doubleValue() > 0.0d);
        txGraph.tx().commit();

        // Also run Persist.NOTHING OLAP traversal (temporalShortestPath), then drop & re-add "nA" to prove
        // worker and boss threads leaked zero usesInTransactions counts!
        assertEquals(2, txg.withComputer().V("nA")
                .temporalShortestPath(org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalPathTarget.EARLIEST_ARRIVAL, 0L)
                .toList().size());
        txGraph.tx().rollback();

        txg.V("nA").drop().iterate();
        txGraph.tx().commit();
        txg.addV("node").property(org.apache.tinkerpop.gremlin.structure.T.id, "nA")
                .property("name", "a-recreated").lifetime(500L, 600L).next();
        txGraph.tx().commit();
        assertEquals("a-recreated", txg.V("nA").values("name").next());
        txGraph.tx().rollback();

        // 2. T4.2: vertexProperties GraphFilter in TinkerGraphComputerView must NOT mutate live TinkerVertex.properties
        final TinkerGraph liveGraph = TinkerGraph.open();
        liveGraph.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
        final GraphTraversalSource lg = liveGraph.traversal();
        final Vertex lv1 = lg.addV("person").property("name", "alice").lifetime(100L, 500L).next();
        final Vertex lv2 = lg.addV("person").property("name", "bob").lifetime(100L, 500L).next();
        lg.addE("knows").from(lv1).to(lv2).lifetime(150L, 250L).next();

        liveGraph.compute()
                .vertexProperties(org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.properties("name"))
                .result(org.apache.tinkerpop.gremlin.process.computer.GraphComputer.ResultGraph.NEW)
                .persist(org.apache.tinkerpop.gremlin.process.computer.GraphComputer.Persist.VERTEX_PROPERTIES)
                .program(org.apache.tinkerpop.gremlin.process.computer.ranking.pagerank.PageRankVertexProgram.build().create(liveGraph))
                .submit().get(10, TimeUnit.SECONDS);

        assertEquals("Live vertex temporal properties must remain intact after filtered OLAP job",
                Lifetime.from(100L, 500L), Lifetime.fromProperties(lg.V(lv1.id()).next()));
        assertEquals(2, lg.V().temporalIntersects(Lifetime.from(200L, 300L)).toList().size());
    }

    @Test
    public void shouldMatchIndexedAndUnindexedSemanticsOnTypeErrorsSelfMutationAndInvalidLifetimes() {
        // 1. T5.1: GremlinTypeErrorException reduction & eager self-mutating temporalEquals(v1).lifetime(...)
        final TinkerGraph unindexed = TinkerGraph.open();
        final TinkerGraph indexed = TinkerGraph.open();
        indexed.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);

        for (final TinkerGraph gInst : new TinkerGraph[]{unindexed, indexed}) {
            final GraphTraversalSource gs = gInst.traversal();
            gs.addV("item").property("name", "strAge").property("age", "twenty").lifetime(100L, 200L).next();
            gs.addV("item").property("name", "numAge").property("age", 30).lifetime(100L, 200L).next();
        }
        assertEquals(
                unindexed.traversal().V().temporalIntersects(Lifetime.from(100L, 200L))
                        .has("age", org.apache.tinkerpop.gremlin.process.traversal.P.gt(20)).values("name").toList(),
                indexed.traversal().V().temporalIntersects(Lifetime.from(100L, 200L))
                        .has("age", org.apache.tinkerpop.gremlin.process.traversal.P.gt(20)).values("name").toList());

        // Self-mutating traversal: g.V().temporalEquals(v1).lifetime(500L, 600L)
        final TinkerGraph mutUnindexed = TinkerGraph.open();
        final TinkerGraph mutIndexed = TinkerGraph.open();
        mutIndexed.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
        final Vertex u1 = mutUnindexed.traversal().addV("n").lifetime(100L, 200L).next();
        mutUnindexed.traversal().addV("n").lifetime(100L, 200L).next();
        final Vertex i1 = mutIndexed.traversal().addV("n").lifetime(100L, 200L).next();
        mutIndexed.traversal().addV("n").lifetime(100L, 200L).next();

        mutUnindexed.traversal().V().temporalEquals(u1).lifetime(500L, 600L).iterate();
        mutIndexed.traversal().V().temporalEquals(i1).lifetime(500L, 600L).iterate();
        assertEquals(2, mutUnindexed.traversal().V().temporalIntersects(Lifetime.from(500L, 600L)).toList().size());
        assertEquals(2, mutIndexed.traversal().V().temporalIntersects(Lifetime.from(500L, 600L)).toList().size());

        // 2. T5.2: Sequential startTime/endTime updates, Cardinality.list startTime, and malformed temporalIntervals
        final TinkerGraph propIndexed = TinkerGraph.open();
        propIndexed.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
        final Vertex pv = propIndexed.addVertex("event");
        pv.property(Lifetime.START_TIME, 100L);
        pv.property(Lifetime.END_TIME, 200L);
        // Transiently set startTime (500) > endTime (200), then fix endTime (600)
        pv.property(Lifetime.START_TIME, 500L);
        pv.property(Lifetime.END_TIME, 600L);
        assertEquals(1, propIndexed.traversal().V().temporalIntersects(Lifetime.from(520L, 580L)).toList().size());
        assertEquals(0, propIndexed.traversal().V().temporalIntersects(Lifetime.from(100L, 200L)).toList().size());

        // Malformed temporalIntervals must evict stale [500, 600) and surface IllegalArgumentException on query
        pv.property(Lifetime.TEMPORAL_INTERVALS, "NOT_AN_INTERVAL");
        try {
            propIndexed.traversal().V().temporalIntersects(Lifetime.from(520L, 580L)).toList();
            fail("Expected IllegalArgumentException when querying vertex with malformed temporalIntervals");
        } catch (final IllegalArgumentException expected) {
            // expected
        }
        // Restoring valid temporalIntervals recovers cleanly
        pv.property(Lifetime.TEMPORAL_INTERVALS, "700:800");
        assertEquals(1, propIndexed.traversal().V().temporalIntersects(Lifetime.from(720L, 780L)).toList().size());

        // Cardinality.list on startTime must not crash at write time when indexed
        final Vertex listV = propIndexed.addVertex("multi");
        listV.property(org.apache.tinkerpop.gremlin.structure.VertexProperty.Cardinality.list, Lifetime.START_TIME, 10L);
        listV.property(org.apache.tinkerpop.gremlin.structure.VertexProperty.Cardinality.list, Lifetime.START_TIME, 20L);
    }

    @Test
    public void shouldPreserveMidTraversalResetAndBranchUnionWindowsAcrossOltpAndOlap() {
        // Regression test for C3: mid-traversal .V() reset and multi-branch union(window, window) in OLTP & OLAP
        final TinkerGraph oltpReset = TinkerGraph.open();
        final TinkerGraph olapReset = TinkerGraph.open();
        for (final TinkerGraph gInst : new TinkerGraph[]{oltpReset, olapReset}) {
            final GraphTraversalSource gs = gInst.traversal();
            final Vertex a = gs.addV("node").property("name", "a").next();
            final Vertex b = gs.addV("node").property("name", "b").next();
            final Vertex c = gs.addV("node").property("name", "c").next();
            gs.addE("contact").from(a).to(b).lifetime(100L, 200L).next();
            gs.addE("contact").from(b).to(c).lifetime(300L, 400L).next();
            gs.addE("contact").from(a).to(c).lifetime(500L, 600L).next();
        }

        // 1. Mid-traversal .V() resets prior window(100, 200), so [300, 400) and [500, 600) are included in both OLTP & OLAP
        final Map<String, Double> oltpMidRanks = collectRanks(
                oltpReset.traversal().V().window(100L, 200L).V().temporalPageRank()
                        .with(TemporalPageRank.propertyName, "midTpr"), "midTpr");
        final Map<String, Double> olapMidRanks = collectRanks(
                olapReset.traversal().withComputer().V().window(100L, 200L).V().temporalPageRank()
                        .with(TemporalPageRank.propertyName, "midTpr"), "midTpr");
        assertEquals(oltpMidRanks.keySet(), olapMidRanks.keySet());
        assertTrue("c must receive non-zero rank after mid-traversal .V() reset", olapMidRanks.get("c") > 0.0d);
        for (final String name : oltpMidRanks.keySet()) {
            assertEquals("Mid-traversal .V() reset mismatch for " + name,
                    oltpMidRanks.get(name), olapMidRanks.get(name), 1e-12);
        }

        // 2. Multi-branch union(window(100, 200), window(500, 600)) includes [100, 200) and [500, 600) while excluding [300, 400)
        final TinkerGraph oltpUnion = TinkerGraph.open();
        final TinkerGraph olapUnion = TinkerGraph.open();
        for (final TinkerGraph gInst : new TinkerGraph[]{oltpUnion, olapUnion}) {
            final GraphTraversalSource gs = gInst.traversal();
            final Vertex a = gs.addV("node").property("name", "a").next();
            final Vertex b = gs.addV("node").property("name", "b").next();
            final Vertex c = gs.addV("node").property("name", "c").next();
            gs.addE("contact").from(a).to(b).lifetime(100L, 200L).next();
            gs.addE("contact").from(b).to(c).lifetime(300L, 400L).next();
            gs.addE("contact").from(a).to(c).lifetime(500L, 600L).next();
        }
        final Map<String, Double> oltpUnionRanks = collectRanks(
                oltpUnion.traversal().V().<Vertex>union(
                        org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.<Vertex>window(100L, 200L),
                        org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.<Vertex>window(500L, 600L))
                        .temporalPageRank().with(TemporalPageRank.propertyName, "uTpr"), "uTpr");
        try {
            collectRanks(
                    olapUnion.traversal().withComputer().V().<Vertex>union(
                            org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.<Vertex>window(100L, 200L),
                            org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.<Vertex>window(500L, 600L))
                            .temporalPageRank().with(TemporalPageRank.propertyName, "uTpr"), "uTpr");
            fail("Expected OLAP heterogeneous union scope feeding shared temporalPageRank to fail fast");
        } catch (final UnsupportedOperationException expected) {
            assertNotNull(expected.getMessage());
        }
        assertTrue("Second branch window [500, 600) must contribute rank to c in OLTP", oltpUnionRanks.get("c") > 0.0d);
    }

    @Test
    public void shouldCoverMediumAndLowFixesForLifetimePropertyMixedPredicatesCloneIndexesAndOptions() throws Exception {
        // 1. C4: 3-arg lifetimeProperty preserves VertexProperty ID, meta-properties, and Cardinality.list history
        final TinkerGraph vpGraph = TinkerGraph.open();
        final GraphTraversalSource vpg = vpGraph.traversal();
        final Vertex person = vpg.addV("person").lifetime(0L, 1000L).next();
        final VertexProperty<String> singleRole = person.property(
                org.apache.tinkerpop.gremlin.structure.VertexProperty.Cardinality.single, "title", "staff", "source", "hr");
        final Object originalVpId = singleRole.id();
        vpg.V(person.id()).lifetimeProperty("title", 100L, 500L).iterate();
        final VertexProperty<Object> updatedSingle = person.property("title");
        assertEquals("3-arg lifetimeProperty must preserve VertexProperty id", originalVpId, updatedSingle.id());
        assertEquals("hr", updatedSingle.value("source"));
        assertEquals(Lifetime.from(100L, 500L), Lifetime.fromProperties(updatedSingle));

        // 4-arg creates Cardinality.list properties; subsequent 3-arg updates all of them without throwing
        vpg.V(person.id())
                .lifetimeProperty("role", "engineer", 100L, 300L)
                .lifetimeProperty("role", "lead", 300L, 600L)
                .iterate();
        vpg.V(person.id()).lifetimeProperty("role", 200L, 800L).iterate();
        final List<VertexProperty<Object>> roles = new ArrayList<>();
        person.properties("role").forEachRemaining(roles::add);
        assertEquals(2, roles.size());
        for (final VertexProperty<Object> roleVp : roles) {
            assertEquals(Lifetime.from(200L, 800L), Lifetime.fromProperties(roleVp));
        }

        // 2. C5.2: IntervalTree.searchOverlaps rejects queryStart > queryEnd
        final org.apache.tinkerpop.gremlin.tinkergraph.structure.IntervalTree<String> tree =
                new org.apache.tinkerpop.gremlin.tinkergraph.structure.IntervalTree<>();
        tree.put(100L, 200L, "v1");
        try {
            tree.searchOverlaps(200L, 100L);
            fail("Expected IllegalArgumentException when queryStart > queryEnd");
        } catch (final IllegalArgumentException expected) {
            // expected
        }

        // 3. T6.1: TinkerTransactionGraph.removeVertex / removeEdge open transaction and convert IDs safely
        final org.apache.commons.configuration2.BaseConfiguration remConf =
                new org.apache.commons.configuration2.BaseConfiguration();
        remConf.setProperty(TinkerGraph.GREMLIN_TINKERGRAPH_VERTEX_ID_MANAGER, AbstractTinkerGraph.DefaultIdManager.LONG.name());
        remConf.setProperty(TinkerGraph.GREMLIN_TINKERGRAPH_EDGE_ID_MANAGER, AbstractTinkerGraph.DefaultIdManager.LONG.name());
        final TinkerTransactionGraph txRemGraph = TinkerTransactionGraph.open(remConf);
        final Vertex rv1 = txRemGraph.addVertex(org.apache.tinkerpop.gremlin.structure.T.id, 10L);
        final Vertex rv2 = txRemGraph.addVertex(org.apache.tinkerpop.gremlin.structure.T.id, 20L);
        final Edge re1 = rv1.addEdge("links", rv2, org.apache.tinkerpop.gremlin.structure.T.id, 30L);
        txRemGraph.tx().commit();
        assertFalse(txRemGraph.tx().isOpen());
        // Pass Integer IDs (requiring Long IdManager conversion) when no tx is open yet
        txRemGraph.removeEdge(30);
        assertTrue(txRemGraph.tx().isOpen());
        txRemGraph.tx().commit();
        assertFalse(txRemGraph.tx().isOpen());
        txRemGraph.removeVertex(10);
        assertTrue(txRemGraph.tx().isOpen());
        txRemGraph.removeVertex(999999); // non-existent ID must safely no-op
        txRemGraph.tx().commit();
        assertFalse(txRemGraph.traversal().E(re1.id()).hasNext());
        assertFalse(txRemGraph.traversal().V(rv1.id()).hasNext());
        assertTrue(txRemGraph.traversal().V(rv2.id()).hasNext());
        txRemGraph.tx().rollback();

        // 4. T6.3: Lifetime.EMPTY.attachTo(element) keeps element cache and TemporalTinkerIndex in sync (UNBOUNDED)
        final TinkerGraph emptyAttachGraph = TinkerGraph.open();
        emptyAttachGraph.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
        final Vertex ev = emptyAttachGraph.traversal().addV("item").lifetime(100L, 200L).next();
        Lifetime.EMPTY.attachTo(ev);
        assertFalse(Lifetime.hasLifetimeProperties(ev));
        org.junit.Assert.assertSame(Lifetime.UNBOUNDED, ((org.apache.tinkerpop.gremlin.structure.temporal.TemporalElement) ev).getLifetime());
        org.junit.Assert.assertSame(Lifetime.UNBOUNDED, Lifetime.fromProperties(ev));
        assertEquals("Cleared vertex must match as UNBOUNDED in TemporalTinkerIndex",
                1, emptyAttachGraph.traversal().V().temporalIntersects(Lifetime.from(5000L, 6000L)).toList().size());

        // 5. T6.4: Mixed ConnectiveP (OrP / AndP) on Lifetime.TEMPORAL_INTERVALS
        final TinkerGraph mixedUnindexed = TinkerGraph.open();
        final TinkerGraph mixedIndexed = TinkerGraph.open();
        mixedIndexed.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
        for (final TinkerGraph mg : new TinkerGraph[]{mixedUnindexed, mixedIndexed}) {
            final GraphTraversalSource mgs = mg.traversal();
            mgs.addV("item").property("name", "untimed").next();
            mgs.addV("item").property("name", "startEndOnly")
                    .property(Lifetime.START_TIME, 100L).property(Lifetime.END_TIME, 300L).next();
            mgs.addV("item").property("name", "exactStr").lifetime(500L, 600L).next();
            mgs.addV("item").property("name", "disjoint").lifetime(800L, 900L).next();
        }
        @SuppressWarnings({"unchecked", "rawtypes"})
        final org.apache.tinkerpop.gremlin.process.traversal.P<Object> mixedOr =
                ((org.apache.tinkerpop.gremlin.process.traversal.P) org.apache.tinkerpop.gremlin.process.traversal.P.eq("500:600"))
                        .or(TemporalP.overlaps(Lifetime.from(200L, 400L)));
        final Set<Object> unindexedOrNames = new HashSet<>(
                mixedUnindexed.traversal().V().has(Lifetime.TEMPORAL_INTERVALS, mixedOr).values("name").toList());
        final Set<Object> indexedOrNames = new HashSet<>(
                mixedIndexed.traversal().V().has(Lifetime.TEMPORAL_INTERVALS, mixedOr).values("name").toList());
        assertEquals(new HashSet<>(Arrays.asList("startEndOnly", "exactStr")), unindexedOrNames);
        assertEquals(unindexedOrNames, indexedOrNames);

        // 6. T6.5 & T6.6: Cloned TinkerGraphStep isolation, lazy custom-key temporal store, and indexed atTime/window
        final TinkerGraph idxViewGraph = TinkerGraph.open();
        idxViewGraph.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
        idxViewGraph.createIndex(Lifetime.TEMPORAL_INTERVALS, Edge.class);
        idxViewGraph.createIndex("customSpan", Vertex.class);
        final GraphTraversalSource ivg = idxViewGraph.traversal();
        final Vertex iv1 = ivg.addV("n").property("name", "v1").property("customSpan", "not-temporal")
                .lifetime(100L, 300L).next();
        final Vertex iv2 = ivg.addV("n").property("name", "v2").property("customSpan", Lifetime.from(150L, 250L))
                .lifetime(100L, 1000L).next();
        final Vertex iv3 = ivg.addV("n").property("name", "v3").lifetime(700L, 900L).next();
        ivg.addE("rel").from(iv1).to(iv2).lifetime(150L, 250L).next();
        ivg.addE("rel").from(iv2).to(iv3).lifetime(750L, 850L).next();

        assertEquals(new HashSet<>(Arrays.asList("v1", "v2")),
                new HashSet<>(ivg.V().atTime(200L).values("name").toList()));
        assertEquals(new HashSet<>(Arrays.asList("v2", "v3")),
                new HashSet<>(ivg.V().window(750L, 800L).values("name").toList()));
        assertEquals(1, ivg.E().atTime(200L).toList().size());
        assertEquals(Collections.singletonList("v2"),
                ivg.V().has("customSpan", TemporalP.intersects(200L)).<String>values("name").toList());

        final org.apache.tinkerpop.gremlin.process.traversal.Traversal.Admin<Vertex, Object> baseTrav =
                ivg.V().temporalIntersects(200L).values("name").asAdmin();
        baseTrav.applyStrategies();
        final org.apache.tinkerpop.gremlin.process.traversal.Traversal.Admin<Vertex, Object> clonedTrav = baseTrav.clone();
        assertEquals(new HashSet<>(baseTrav.toList()), new HashSet<>(clonedTrav.toList()));

        // 7. G7.4: TemporalShortestPath & TemporalOptions option tokens and flexible "target" handling
        assertTrue(org.apache.tinkerpop.gremlin.jsr223.CoreImports.getClassImports().contains(
                org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.TemporalShortestPath.class));
        assertTrue(org.apache.tinkerpop.gremlin.jsr223.CoreImports.getClassImports().contains(
                org.apache.tinkerpop.gremlin.process.traversal.step.util.TemporalOptions.class));

        final List<org.apache.tinkerpop.gremlin.process.traversal.Path> tspPaths = ivg.withComputer().V(iv1.id())
                .temporalShortestPath()
                .with(org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.TemporalShortestPath.target,
                        org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalPathTarget.EARLIEST_ARRIVAL)
                .with(org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.TemporalShortestPath.initialTime, 100L)
                .with(org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.TemporalShortestPath.edges,
                        org.apache.tinkerpop.gremlin.structure.Direction.OUT)
                .with(org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.ShortestPath.target,
                        org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.has("name", "v2"))
                .toList();
        assertEquals(1, tspPaths.size());
    }

    // ════════════════════════════════════════════════════════════════════════
    // H. SYSTEMATIC MULTI-ENGINE DIFFERENTIAL ORACLE & SECOND-PASS REGRESSIONS
    // ════════════════════════════════════════════════════════════════════════

    @Test
    public void shouldPassSystematicMultiEngineDifferentialOracle() throws Exception {
        final TinkerGraph unindexed = TinkerGraph.open();
        final TinkerGraph indexed = TinkerGraph.open();
        indexed.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
        indexed.createIndex(Lifetime.TEMPORAL_INTERVALS, Edge.class);
        indexed.createIndex("span", Vertex.class);

        final TinkerTransactionGraph txIndexed = TinkerTransactionGraph.open();
        txIndexed.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
        txIndexed.createIndex(Lifetime.TEMPORAL_INTERVALS, Edge.class);
        txIndexed.createIndex("span", Vertex.class);

        final TinkerGraph olapGraph = TinkerGraph.open();

        // Deterministic boundary + seeded multi-interval lifetimes
        final java.util.Random rng = new java.util.Random(42L);
        final List<Lifetime> vertexLifetimes = new ArrayList<>();
        vertexLifetimes.add(Lifetime.UNBOUNDED); // v0: untimed open-world
        vertexLifetimes.add(Lifetime.from(Lifetime.MAX_MILLIS, Lifetime.MAX_MILLIS)); // v1: point at Long.MAX_VALUE
        vertexLifetimes.add(Lifetime.from(Lifetime.MIN_MILLIS, 0L)); // v2: [-inf, 0)
        vertexLifetimes.add(Lifetime.from(0L, Lifetime.MAX_MILLIS)); // v3: [0, +inf)
        vertexLifetimes.add(Lifetime.from(-5000L, -1000L)); // v4: negative pre-1970
        vertexLifetimes.add(Lifetime.from(100L, 200L).addInterval(200L, 200L)); // v5: abutting half-open + point [100, 200]
        vertexLifetimes.add(Lifetime.from(100L, 300L).addInterval(500L, 800L)); // v6: disjoint multi-interval
        vertexLifetimes.add(Lifetime.from(200L, 600L)); // v7: single standard
        vertexLifetimes.add(Lifetime.from(300L, 300L)); // v8: instantaneous point
        for (int i = 0; i < 6; i++) {
            final long s1 = (rng.nextInt(20) - 5) * 100L;
            final long e1 = s1 + rng.nextInt(5) * 100L;
            Lifetime lt = Lifetime.from(s1, e1);
            if (rng.nextBoolean()) {
                final long s2 = e1 + (1 + rng.nextInt(4)) * 100L;
                final long e2 = s2 + rng.nextInt(5) * 100L;
                lt = lt.addInterval(s2, e2);
            }
            vertexLifetimes.add(lt);
        }

        for (final Graph gInst : new Graph[]{unindexed, indexed, txIndexed, olapGraph}) {
            final GraphTraversalSource gs = gInst.traversal();
            final List<Vertex> created = new ArrayList<>();
            for (int i = 0; i < vertexLifetimes.size(); i++) {
                final Lifetime lt = vertexLifetimes.get(i);
                final String name = "v" + i;
                final Vertex v;
                if (i == 0) {
                    // Truly untimed open-world vertex
                    v = gs.addV("node").property("name", name).property("span", lt).next();
                } else {
                    v = gs.addV("node").property("name", name).property("span", lt).lifetime(lt).next();
                }
                created.add(v);
            }
            // Connect causal & multi-interval edges valid within endpoint lifetimes
            final Vertex v0 = created.get(0); // UNBOUNDED
            final Vertex v4 = created.get(4); // [-5000, -1000)
            final Vertex v6 = created.get(6); // [100, 300) U [500, 800)
            final Vertex v7 = created.get(7); // [200, 600)
            gs.addE("flight").from(v0).to(v4).property("ename", "e_neg1").lifetime(-4500L, -3000L).next();
            gs.addE("flight").from(v4).to(v0).property("ename", "e_neg2").lifetime(-2500L, -1500L).next();
            gs.addE("flight").from(v6).to(v7).property("ename", "e_mid1").lifetime(200L, 280L).next();
            gs.addE("flight").from(v7).to(v6).property("ename", "e_mid2").lifetime(520L, 580L).next();
            // Anti-causal edge pair: v0 -> v7 at [500, 550) followed by v7 -> v0 at [220, 260)
            gs.addE("flight").from(v0).to(v7).property("ename", "e_late").lifetime(500L, 550L).next();
            gs.addE("flight").from(v7).to(v0).property("ename", "e_early").lifetime(220L, 260L).next();
            gs.addE("flight").from(v0).to(v0).property("ename", "e_unbounded").next();
        }

        // Verify parity across unindexed TinkerGraph, indexed TinkerGraph, AND uncommitted txIndexed draft first,
        // then commit txIndexed and re-verify!
        final List<Lifetime> queryTargets = Arrays.asList(
                Lifetime.UNBOUNDED,
                Lifetime.from(Lifetime.MAX_MILLIS, Lifetime.MAX_MILLIS),
                Lifetime.from(Lifetime.MIN_MILLIS, Lifetime.MIN_MILLIS),
                Lifetime.from(-4000L, -2000L),
                Lifetime.from(100L, 200L),
                Lifetime.from(200L, 200L),
                Lifetime.from(200L, 500L),
                Lifetime.from(150L, 250L).addInterval(550L, 650L)
        );
        final org.apache.tinkerpop.gremlin.process.traversal.Temporal[] allAllenAndSetOps =
                new org.apache.tinkerpop.gremlin.process.traversal.Temporal[]{
                        org.apache.tinkerpop.gremlin.process.traversal.Temporal.intersects,
                        org.apache.tinkerpop.gremlin.process.traversal.Temporal.disjoint,
                        org.apache.tinkerpop.gremlin.process.traversal.Temporal.overlaps,
                        org.apache.tinkerpop.gremlin.process.traversal.Temporal.precedes,
                        org.apache.tinkerpop.gremlin.process.traversal.Temporal.succeeds,
                        org.apache.tinkerpop.gremlin.process.traversal.Temporal.overlappedBy,
                        org.apache.tinkerpop.gremlin.process.traversal.Temporal.meets,
                        org.apache.tinkerpop.gremlin.process.traversal.Temporal.metBy,
                        org.apache.tinkerpop.gremlin.process.traversal.Temporal.during,
                        org.apache.tinkerpop.gremlin.process.traversal.Temporal.contains,
                        org.apache.tinkerpop.gremlin.process.traversal.Temporal.eq,
                        org.apache.tinkerpop.gremlin.process.traversal.Temporal.starts,
                        org.apache.tinkerpop.gremlin.process.traversal.Temporal.startedBy,
                        org.apache.tinkerpop.gremlin.process.traversal.Temporal.finishes,
                        org.apache.tinkerpop.gremlin.process.traversal.Temporal.finishedBy
                };

        for (int phase = 0; phase < 2; phase++) {
            if (phase == 1) {
                txIndexed.tx().commit();
            }
            final GraphTraversalSource gu = unindexed.traversal();
            final GraphTraversalSource gi = indexed.traversal();
            final GraphTraversalSource gt = txIndexed.traversal();

            // Specifically assert [Long.MAX_VALUE, Long.MAX_VALUE] matches temporalFinishes(Lifetime.UNBOUNDED)
            assertTrue(gu.V().temporalFinishes(Lifetime.UNBOUNDED).values("name").toList().contains("v1"));
            assertEquals(new HashSet<>(gu.V().temporalFinishes(Lifetime.UNBOUNDED).values("name").toList()),
                    new HashSet<>(gi.V().temporalFinishes(Lifetime.UNBOUNDED).values("name").toList()));
            assertEquals(new HashSet<>(gu.V().temporalFinishes(Lifetime.UNBOUNDED).values("name").toList()),
                    new HashSet<>(gt.V().temporalFinishes(Lifetime.UNBOUNDED).values("name").toList()));

            for (final Lifetime q : queryTargets) {
                for (final org.apache.tinkerpop.gremlin.process.traversal.Temporal op : allAllenAndSetOps) {
                    for (final boolean isAny : new boolean[]{false, true}) {
                        for (final boolean isNeg : new boolean[]{false, true}) {
                            TemporalP pred = new TemporalP(op, q);
                            if (isAny) pred = pred.any();
                            if (isNeg) pred = pred.negate();

                            final Set<Object> expElem = new HashSet<>(
                                    gu.V().has(Lifetime.TEMPORAL_INTERVALS, pred).values("name").toList());
                            final Set<Object> idxElem = new HashSet<>(
                                    gi.V().has(Lifetime.TEMPORAL_INTERVALS, pred).values("name").toList());
                            final Set<Object> txElem = new HashSet<>(
                                    gt.V().has(Lifetime.TEMPORAL_INTERVALS, pred).values("name").toList());
                            final String ctx = "phase=" + phase + " op=" + op + " any=" + isAny + " neg=" + isNeg + " q=" + q;
                            assertEquals("Indexed element mismatch: " + ctx, expElem, idxElem);
                            assertEquals("TxIndexed element mismatch: " + ctx, expElem, txElem);

                            final Set<Object> expCustom = new HashSet<>(
                                    gu.V().has("span", pred).values("name").toList());
                            final Set<Object> idxCustom = new HashSet<>(
                                    gi.V().has("span", pred).values("name").toList());
                            final Set<Object> txCustom = new HashSet<>(
                                    gt.V().has("span", pred).values("name").toList());
                            assertEquals("Indexed custom-key mismatch: " + ctx, expCustom, idxCustom);
                            assertEquals("TxIndexed custom-key mismatch: " + ctx, expCustom, txCustom);
                        }
                    }
                }
            }

            // Verify atTime & window across OLTP unindexed, OLTP indexed, OLTP txIndexed, and OLAP GraphComputer
            for (final long inst : new long[]{-3500L, 150L, 200L, 300L, Lifetime.MAX_MILLIS}) {
                final Set<Object> uAt = new HashSet<>(gu.V().atTime(inst).values("name").toList());
                final Set<Object> iAt = new HashSet<>(gi.V().atTime(inst).values("name").toList());
                final Set<Object> tAt = new HashSet<>(gt.V().atTime(inst).values("name").toList());
                final Set<Object> cAt = new HashSet<>(olapGraph.traversal().withComputer().V().atTime(inst).values("name").toList());
                assertEquals("atTime(" + inst + ") indexed", uAt, iAt);
                assertEquals("atTime(" + inst + ") txIndexed", uAt, tAt);
                assertEquals("atTime(" + inst + ") OLAP", uAt, cAt);
            }
            for (final Lifetime win : Arrays.asList(Lifetime.from(-4000L, -2000L), Lifetime.from(150L, 550L))) {
                final Set<Object> uWin = new HashSet<>(gu.V().window(win).out("flight").values("name").toList());
                final Set<Object> iWin = new HashSet<>(gi.V().window(win).out("flight").values("name").toList());
                final Set<Object> tWin = new HashSet<>(gt.V().window(win).out("flight").values("name").toList());
                final Set<Object> cWin = new HashSet<>(olapGraph.traversal().withComputer().V().window(win).out("flight").values("name").toList());
                assertEquals("window(" + win + ") indexed", uWin, iWin);
                assertEquals("window(" + win + ") txIndexed", uWin, tWin);
                assertEquals("window(" + win + ") OLAP", uWin, cWin);
            }
        }
        txIndexed.tx().rollback();

        // 2. IncidentToAdjacentStrategy MUST NOT erase edges before TemporalPathFilterStep!
        // sequentialPath("flight") traverses the second hop; the first hop uses raw .outE().inV() so
        // IncidentToAdjacentStrategy would rewrite it to .out() if TemporalPathFilterStep did not invalidate it!
        final List<String> seqFromV6 = unindexed.traversal().V().has("name", "v6")
                .outE("flight").inV()
                .sequentialPath("flight")
                .<String>values("name").toList();
        assertEquals(Collections.singletonList("v6"), seqFromV6);

        final TinkerGraph antiGraph = TinkerGraph.open();
        final GraphTraversalSource ags = antiGraph.traversal();
        final Vertex pA = ags.addV("n").property("name", "pA").next();
        final Vertex pB = ags.addV("n").property("name", "pB").next();
        final Vertex pC = ags.addV("n").property("name", "pC").next();
        ags.addE("anti").from(pA).to(pB).lifetime(500L, 550L).next();
        ags.addE("anti").from(pB).to(pC).lifetime(220L, 260L).next();
        final List<String> antiCausal = ags.V(pA.id())
                .outE("anti").inV()
                .sequentialPath("anti")
                .<String>values("name").toList();
        assertTrue("Anti-causal outE().inV().sequentialPath() must be rejected even with IncidentToAdjacentStrategy",
                antiCausal.isEmpty());

        final List<String> continuousFromV6 = unindexed.traversal().V().has("name", "v6")
                .outE("flight").inV()
                .continuousPath("flight")
                .<String>values("name").toList();
        assertEquals("continuousPath must accept overlapping [220,260) to v0 and reject disjoint [520,580) to v6",
                Collections.singletonList("v0"), continuousFromV6);

        // 3. 0-arg temporalShortestPath() across ALL 4 TemporalPathTargets (including negative pre-1970 forward
        // paths and positive backward LATEST_DEPARTURE / LATEST_ARRIVAL paths) vs OLTP tbfs!
        for (final org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalPathTarget target :
                org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalPathTarget.values()) {
            final long refInit = org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalShortestPathVertexProgram
                    .defaultInitialTimeFor(target);
            for (final String startName : new String[]{"v0", "v6", "v7"}) {
                final Set<String> tbfsReachable = new HashSet<>();
                final Map<Vertex, Long> tbfsMap = unindexed.traversal().V().has("name", startName)
                        .tbfs(target, refInit).next();
                for (final Vertex dest : tbfsMap.keySet()) {
                    tbfsReachable.add(dest.value("name"));
                }
                final Set<String> tspReachable = new HashSet<>();
                for (final org.apache.tinkerpop.gremlin.process.traversal.Path p :
                        olapGraph.traversal().withComputer().V().has("name", startName)
                                .temporalShortestPath()
                                .with(org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.TemporalShortestPath.target, target)
                                .toList()) {
                    if (p.size() > 1) {
                        final Vertex dest = (Vertex) p.objects().get(p.size() - 1);
                        if (!startName.equals(dest.value("name"))) {
                            tspReachable.add(dest.value("name"));
                        }
                    }
                }
                assertEquals("0-arg temporalShortestPath vs tbfs reachable destinations mismatch for target="
                                + target + " start=" + startName,
                        tbfsReachable, tspReachable);
            }
        }
        // Explicitly confirm pre-1970 negative path v0 -> v4 is found by 0-arg forward temporalShortestPath()
        assertTrue(olapGraph.traversal().withComputer().V().has("name", "v0")
                .temporalShortestPath()
                .with(org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.ShortestPath.target,
                        org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.has("name", "v4"))
                .hasNext());
        // Explicitly confirm positive-timestamp backward path into v7 is found by 0-arg LATEST_DEPARTURE
        assertTrue(olapGraph.traversal().withComputer().V().has("name", "v7")
                .temporalShortestPath()
                .with(org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.TemporalShortestPath.target,
                        org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalPathTarget.LATEST_DEPARTURE)
                .with(org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.ShortestPath.target,
                        org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.has("name", "v6"))
                .hasNext());

        // Verify setEdgeTraversal does not mutate caller traversal & setActiveWindow is idempotent
        final GraphTraversal<Vertex, Edge> callerEdgeTrav =
                org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.outE("flight");
        final int origCallerStepCount = callerEdgeTrav.asAdmin().getSteps().size();
        final org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.TemporalShortestPathVertexProgramStep tspStep =
                new org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.TemporalShortestPathVertexProgramStep(
                        olapGraph.traversal().V().asAdmin());
        tspStep.setActiveWindow(Lifetime.from(100L, 500L));
        tspStep.setEdgeTraversal(callerEdgeTrav);
        tspStep.setActiveWindow(Lifetime.from(200L, 400L));
        assertEquals("Caller edge traversal must not be mutated", origCallerStepCount, callerEdgeTrav.asAdmin().getSteps().size());
        assertEquals("Repeated setActiveWindow must not accumulate duplicate WindowSteps",
                origCallerStepCount + 1, tspStep.getEdgeTraversal().getSteps().size());

        // 4. CoalesceStep with distinct branch windows before OLAP temporalPageRank must match OLTP
        final TinkerGraph coalOltp = TinkerGraph.open();
        final TinkerGraph coalOlap = TinkerGraph.open();
        for (final TinkerGraph cg : new TinkerGraph[]{coalOltp, coalOlap}) {
            final GraphTraversalSource cgs = cg.traversal();
            final Vertex ca = cgs.addV("n").property("name", "a").lifetime(0L, 1000L).next();
            final Vertex cb = cgs.addV("n").property("name", "b").lifetime(0L, 1000L).next();
            final Vertex cc = cgs.addV("n").property("name", "c").lifetime(500L, 1000L).next();
            cgs.addE("e").from(ca).to(cb).lifetime(150L, 250L).next();
            cgs.addE("e").from(cb).to(ca).lifetime(600L, 700L).next();
            cgs.addE("e").from(cb).to(cc).lifetime(600L, 700L).next();
            cgs.addE("e").from(cc).to(cc).lifetime(650L, 750L).next();
        }
        final Map<String, Double> coalOltpRanks = collectRanks(coalOltp.traversal().V()
                .<Vertex>coalesce(
                        org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.window(100L, 300L),
                        org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.window(500L, 800L))
                .temporalPageRank().with(TemporalPageRank.propertyName, "cr"), "cr");
        assertFalse(coalOltpRanks.isEmpty());
        try {
            collectRanks(coalOlap.traversal().withComputer().V()
                    .<Vertex>coalesce(
                            org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.window(100L, 300L),
                            org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.window(500L, 800L))
                    .temporalPageRank().with(TemporalPageRank.propertyName, "cr"), "cr");
            fail("Expected OLAP heterogeneous coalesce scopes feeding shared temporalPageRank to fail fast");
        } catch (final UnsupportedOperationException expected) {
            assertNotNull(expected.getMessage());
        }

        // 5. LifetimeStep with propertyKey != null for ADD and DROP (SOFT & HARD)
        final TinkerGraph propMutGraph = TinkerGraph.open();
        final GraphTraversalSource pmg = propMutGraph.traversal();
        final Vertex pv = pmg.addV("person").lifetime(0L, 1000L)
                .lifetimeProperty("role", "dev", 100L, 300L).next();
        // ADD interval [500, 700) to key "role" via LifetimeStep(..., "role", null, ADD)
        final GraphTraversal.Admin<Vertex, Vertex> addStepTrav = pmg.V(pv.id()).asAdmin();
        addStepTrav.addStep(new org.apache.tinkerpop.gremlin.process.traversal.step.map.LifetimeStep<>(
                addStepTrav, 500L, 700L, "role", null,
                org.apache.tinkerpop.gremlin.process.traversal.step.map.LifetimeStep.LifetimeMode.ADD));
        addStepTrav.iterate();
        assertEquals(Lifetime.from(100L, 300L).addInterval(500L, 700L),
                Lifetime.fromProperties(pmg.V(pv.id()).next().property("role")));

        // DROP interval [100, 300) from key "role" via SOFT -> retains [500, 700)
        final GraphTraversal.Admin<Vertex, Vertex> dropPartTrav = pmg.V(pv.id()).asAdmin();
        dropPartTrav.addStep(new org.apache.tinkerpop.gremlin.process.traversal.step.map.LifetimeStep<>(
                dropPartTrav, 100L, 300L, "role", null,
                org.apache.tinkerpop.gremlin.process.traversal.step.map.LifetimeStep.LifetimeMode.DROP,
                Lifetime.DropMode.SOFT));
        dropPartTrav.iterate();
        assertEquals(Lifetime.from(500L, 700L),
                Lifetime.fromProperties(pmg.V(pv.id()).next().property("role")));

        // DROP remaining [500, 700) via SOFT must throw IllegalArgumentException without removing property
        try {
            final GraphTraversal.Admin<Vertex, Vertex> dropSoftEmpty = pmg.V(pv.id()).asAdmin();
            dropSoftEmpty.addStep(new org.apache.tinkerpop.gremlin.process.traversal.step.map.LifetimeStep<>(
                    dropSoftEmpty, 500L, 700L, "role", null,
                    org.apache.tinkerpop.gremlin.process.traversal.step.map.LifetimeStep.LifetimeMode.DROP,
                    Lifetime.DropMode.SOFT));
            dropSoftEmpty.iterate();
            fail("Expected IllegalArgumentException for SOFT drop emptying vertex property");
        } catch (final IllegalArgumentException expected) {
            assertEquals(Lifetime.from(500L, 700L),
                    Lifetime.fromProperties(pmg.V(pv.id()).next().property("role")));
        }

        // DROP remaining [500, 700) via HARD removes the VertexProperty cleanly
        final GraphTraversal.Admin<Vertex, Vertex> dropHardEmpty = pmg.V(pv.id()).asAdmin();
        dropHardEmpty.addStep(new org.apache.tinkerpop.gremlin.process.traversal.step.map.LifetimeStep<>(
                dropHardEmpty, 500L, 700L, "role", null,
                org.apache.tinkerpop.gremlin.process.traversal.step.map.LifetimeStep.LifetimeMode.DROP,
                Lifetime.DropMode.HARD));
        dropHardEmpty.iterate();
        assertFalse(pmg.V(pv.id()).properties("role").hasNext());

        // 6. TinkerTransactionGraph concurrent insert snapshot visibility parity (unindexed vs indexed)
        final TinkerTransactionGraph snapUnindexed = TinkerTransactionGraph.open();
        final TinkerTransactionGraph snapIndexed = TinkerTransactionGraph.open();
        snapIndexed.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
        for (final TinkerTransactionGraph sg : new TinkerTransactionGraph[]{snapUnindexed, snapIndexed}) {
            sg.traversal().addV("n").property("name", "initial").lifetime(100L, 500L).next();
            sg.tx().commit();
        }
        // Open reader transactions BEFORE another thread inserts & commits a new vertex
        assertEquals(1, snapUnindexed.traversal().V().atTime(200L).toList().size());
        assertEquals(1, snapIndexed.traversal().V().atTime(200L).toList().size());
        final ExecutorService writerExec = Executors.newSingleThreadExecutor();
        try {
            writerExec.submit(() -> {
                for (final TinkerTransactionGraph sg : new TinkerTransactionGraph[]{snapUnindexed, snapIndexed}) {
                    sg.traversal().addV("n").property("name", "concurrentNew").lifetime(100L, 500L).next();
                    sg.tx().commit();
                }
            }).get(5, TimeUnit.SECONDS);
        } finally {
            writerExec.shutdownNow();
        }
        // Open reader transactions must BOTH hide "concurrentNew" (snapshot parity!), then see it after reopening
        assertEquals(new HashSet<>(snapUnindexed.traversal().V().atTime(200L).values("name").toList()),
                new HashSet<>(snapIndexed.traversal().V().atTime(200L).values("name").toList()));
        assertEquals(Collections.singleton("initial"),
                new HashSet<>(snapUnindexed.traversal().V().atTime(200L).values("name").toList()));
        snapUnindexed.tx().rollback();
        snapIndexed.tx().rollback();
        assertEquals(new HashSet<>(Arrays.asList("initial", "concurrentNew")),
                new HashSet<>(snapUnindexed.traversal().V().atTime(200L).values("name").toList()));
        assertEquals(new HashSet<>(Arrays.asList("initial", "concurrentNew")),
                new HashSet<>(snapIndexed.traversal().V().atTime(200L).values("name").toList()));
        snapUnindexed.tx().rollback();
        snapIndexed.tx().rollback();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void shouldExecuteTemporalGremlinLangQueriesEndToEndOnTinkerGraph() throws Exception {
        final TinkerGraph graph = TinkerGraph.open();
        final GraphTraversalSource g = graph.traversal();
        final org.apache.tinkerpop.gremlin.jsr223.GremlinLangScriptEngine engine =
                new org.apache.tinkerpop.gremlin.jsr223.GremlinLangScriptEngine();
        final javax.script.Bindings bindings = new javax.script.SimpleBindings();
        bindings.put("g", g);

        // 1. Mutate lifetimes & intervals via gremlin-lang
        ((Traversal<?, ?>) engine.eval(
                "g.addV('person').property('name', 'a').lifetime(100L, 400L).addInterval(600L, 900L).dropInterval(200L, 300L, DropMode.SOFT).as('a')" +
                ".addV('person').property('name', 'b').lifetime(100L, 900L).as('b')" +
                ".addV('person').property('name', 'c').lifetime(100L, 900L).as('c')" +
                ".addE('knows').from('a').to('b').lifetime(100L, 200L)" +
                ".addE('knows').from('b').to('c').lifetime(300L, 500L)", bindings)).iterate();

        // 2. Verify lifetime getter, atTime(), window(), Allen filter + Temporal.ANY, and TemporalP Ligozat predicates
        final Lifetime aLt = (Lifetime) ((Traversal<?, ?>) engine.eval(
                "g.V().has('name', 'a').getLifetime()", bindings)).next();
        assertEquals(Lifetime.fromTemporalIntervals("100:200,300:400,600:900"), aLt);

        final List<String> at150 = ((Traversal<?, String>) engine.eval(
                "g.V().atTime(150L).values('name')", bindings)).toList();
        assertEquals(new HashSet<>(Arrays.asList("a", "b", "c")), new HashSet<>(at150));

        final List<String> at250 = ((Traversal<?, String>) engine.eval(
                "g.V().atTime(250L).values('name')", bindings)).toList();
        assertEquals(new HashSet<>(Arrays.asList("b", "c")), new HashSet<>(at250));

        final List<String> anyBefore = ((Traversal<?, String>) engine.eval(
                "g.V().temporalBefore(Lifetime.from(250L, 260L)).with(TemporalOptions.quantifier, Temporal.Quantifier.ANY).values('name')", bindings)).toList();
        assertEquals(Collections.singletonList("a"), anyBefore);

        final List<String> ligozatAnyMatch = ((Traversal<?, String>) engine.eval(
                "g.V().has('name', 'a').as('a').V().has('name', 'b').where(TemporalP.between(Temporal.finishedBy, Temporal.startedBy, 'a').any()).values('name')", bindings)).toList();
        assertEquals(Collections.singletonList("b"), ligozatAnyMatch);

        final List<String> ligozatExactMatch = ((Traversal<?, String>) engine.eval(
                "g.V().has('name', 'c').as('c').V().has('name', 'b').where(TemporalP.between(Temporal.finishedBy, Temporal.startedBy, 'c')).values('name')", bindings)).toList();
        assertEquals(Collections.singletonList("b"), ligozatExactMatch);

        // 3. Sequential path, TBFS, and TemporalPageRank via gremlin-lang
        final List<String> seqReach = ((Traversal<?, String>) engine.eval(
                "g.V().has('name', 'a').sequentialPath(50L, 200L, 'knows').sequentialPath(50L, 200L, 'knows').values('name')", bindings)).toList();
        assertEquals(Collections.singletonList("c"), seqReach);

        final Map<Vertex, Long> tbfsLang = (Map<Vertex, Long>) ((Traversal<?, ?>) engine.eval(
                "g.V().has('name', 'a').tbfs(TemporalPathTarget.EARLIEST_ARRIVAL, 100L)", bindings)).next();
        final Map<Vertex, Long> tbfsJava = g.V().has("name", "a").tbfs(TemporalPathTarget.EARLIEST_ARRIVAL, 100L).next();
        assertEquals(tbfsJava, tbfsLang);

        ((Traversal<?, ?>) engine.eval(
                "g.V().temporalPageRank().with(TemporalPageRank.alpha, 0.85d).with(TemporalPageRank.beta, 0.5d).with(TemporalPageRank.propertyName, 'langPr')", bindings)).iterate();
        final Map<String, Double> prLang = collectRanks(g.V(), "langPr");
        g.V().temporalPageRank().with(TemporalPageRank.alpha, 0.85d).with(TemporalPageRank.beta, 0.5d).with(TemporalPageRank.propertyName, "javaPr").iterate();
        final Map<String, Double> prJava = collectRanks(g.V(), "javaPr");
        assertEquals(prJava.keySet(), prLang.keySet());
        for (final String k : prJava.keySet()) {
            assertEquals(prJava.get(k), prLang.get(k), 1e-9);
        }

        // 4. OLAP temporalShortestPath via gremlin-lang against GraphComputer
        final javax.script.Bindings olapBindings = new javax.script.SimpleBindings();
        olapBindings.put("g", graph.traversal().withComputer());
        final List<Path> olapLang = ((Traversal<?, Path>) engine.eval(
                "g.V().has('name', 'a').temporalShortestPath().with(TemporalShortestPath.target, TemporalPathTarget.EARLIEST_ARRIVAL).with(TemporalShortestPath.initialTime, 100L)", olapBindings)).toList();
        final List<Path> olapJava = graph.traversal().withComputer().V().has("name", "a")
                .temporalShortestPath()
                .with(TemporalShortestPath.target, TemporalPathTarget.EARLIEST_ARRIVAL)
                .with(TemporalShortestPath.initialTime, 100L)
                .toList();
        assertEquals(olapJava.size(), olapLang.size());
    }

    @Test
    public void shouldResolveReferenceElementsAndPreserveOlapUnionScopesAndDestinationLifetimes() {
        // 1. ReferenceVertex / ReferenceEdge / ReferenceVertexProperty resolution across unindexed, indexed, and transactional graphs
        final TinkerGraph unindexed = TinkerGraph.open();
        final TinkerGraph indexed = TinkerGraph.open();
        indexed.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);
        indexed.createIndex(Lifetime.TEMPORAL_INTERVALS, Edge.class);
        indexed.createIndex("span", Vertex.class);
        final TinkerTransactionGraph txGraph = TinkerTransactionGraph.open();
        txGraph.createIndex(Lifetime.TEMPORAL_INTERVALS, Vertex.class);

        for (final Graph gInst : new Graph[]{unindexed, indexed, txGraph}) {
            final GraphTraversalSource gs = gInst.traversal();
            final Vertex v1 = gs.addV("item").property("name", "v1").property("span", "100:200").lifetime(100L, 200L).next();
            final Vertex v2 = gs.addV("item").property("name", "v2").property("span", "300:400").lifetime(300L, 400L).next();
            final Vertex v3 = gs.addV("item").property("name", "untimed").next();
            final Edge e1 = gs.addE("link").from(v1).to(v3).property("ename", "e1").lifetime(120L, 180L).next();
            gs.addE("link").from(v2).to(v3).property("ename", "e2").lifetime(320L, 380L).next();
            if (gInst.features().graph().supportsTransactions()) {
                gInst.tx().commit();
            }

            final org.apache.tinkerpop.gremlin.structure.util.reference.ReferenceVertex refV1 =
                    new org.apache.tinkerpop.gremlin.structure.util.reference.ReferenceVertex(v1.id(), v1.label());
            final org.apache.tinkerpop.gremlin.structure.util.reference.ReferenceVertex missingRef =
                    new org.apache.tinkerpop.gremlin.structure.util.reference.ReferenceVertex("nonexistent-id", "item");
            final org.apache.tinkerpop.gremlin.structure.util.reference.ReferenceEdge refE1 =
                    new org.apache.tinkerpop.gremlin.structure.util.reference.ReferenceEdge(
                            e1.id(), e1.label(),
                            new org.apache.tinkerpop.gremlin.structure.util.reference.ReferenceVertex(v3.id(), v3.label()),
                            refV1);

            assertEquals(Collections.singletonList("v1"), gs.V().temporalEquals(refV1).values("name").toList());
            assertEquals(Collections.emptyList(), gs.V().temporalEquals(missingRef).values("name").toList());
            assertEquals(Collections.singletonList("v1"),
                    gs.V().has(Lifetime.TEMPORAL_INTERVALS, TemporalP.eq(refV1)).values("name").toList());
            assertEquals(Collections.singletonList("v1"),
                    gs.V().has("span", TemporalP.eq(refV1)).values("name").toList());
            assertEquals(Collections.singletonList("e1"), gs.E().temporalEquals(refE1).values("ename").toList());
            if (gInst.features().graph().supportsTransactions()) {
                gInst.tx().commit();
            }
        }

        // 2. OLAP union(window(100, 200), window(500, 600)).out("contact") must preserve per-branch temporal scopes
        final TinkerGraph unionGraph = TinkerGraph.open();
        final GraphTraversalSource ug = unionGraph.traversal();
        final Vertex a = ug.addV("node").property("name", "a").next();
        final Vertex b = ug.addV("node").property("name", "b").next();
        final Vertex c = ug.addV("node").property("name", "c").next();
        final Vertex d = ug.addV("node").property("name", "d").next();
        final Vertex e = ug.addV("node").property("name", "e").next();
        ug.addE("contact").from(a).to(b).lifetime(100L, 200L).next();
        ug.addE("contact").from(a).to(d).lifetime(300L, 400L).next(); // outside both windows!
        ug.addE("contact").from(a).to(c).lifetime(500L, 600L).next();
        ug.addE("contact").from(b).to(e).lifetime(500L, 600L).next(); // only alive in branch 2 window, NOT branch 1!

        final Set<Object> oltpHop1 = new HashSet<>(ug.V(a).<Vertex>union(
                org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.<Vertex>window(100L, 200L),
                org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.<Vertex>window(500L, 600L))
                .out("contact").values("name").toList());
        assertEquals(new HashSet<>(Arrays.asList("b", "c")), oltpHop1);
        // Heterogeneous union scopes feeding a shared downstream hop in OLAP must fail fast rather than
        // conservatively widening GraphFilter to w1 U w2 (which would over-approximate multi-hop results).
        try {
            ug.withComputer().V(a).<Vertex>union(
                    org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.<Vertex>window(100L, 200L),
                    org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.<Vertex>window(500L, 600L))
                    .out("contact").values("name").toList();
            fail("Expected OLAP heterogeneous union scope feeding shared hop to fail fast");
        } catch (final UnsupportedOperationException expected) {
            assertNotNull(expected.getMessage());
        }

        // Placing the hop and value projection inside each branch executes identically in OLTP and OLAP:
        final List<Object> oltpHop2 = ug.V(a).<Object>union(
                org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.<Vertex>window(100L, 200L).out("contact").out("contact").values("name"),
                org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.<Vertex>window(500L, 600L).out("contact").out("contact").values("name"))
                .toList();
        final List<Object> olapHop2 = ug.withComputer().V(a).<Object>union(
                org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.<Vertex>window(100L, 200L).out("contact").out("contact").values("name"),
                org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.<Vertex>window(500L, 600L).out("contact").out("contact").values("name"))
                .toList();
        assertEquals(Collections.emptyList(), oltpHop2);
        assertEquals(oltpHop2, olapHop2);

        // 3. OLAP TemporalShortestPathVertexProgram respects timed destination vertex lifetime across static edge
        final TinkerGraph tspGraph = TinkerGraph.open();
        final GraphTraversalSource tg = tspGraph.traversal();
        final Vertex s = tg.addV("n").property("name", "s").next();
        final Vertex mid = tg.addV("n").property("name", "mid").lifetime(500L, 600L).next();
        final Vertex dst = tg.addV("n").property("name", "dst").next();
        tg.addE("link").from(s).to(mid).next(); // static edge, constrained by mid's [500, 600)
        tg.addE("link").from(mid).to(dst).lifetime(520L, 580L).next();
        // With deadline 400L backwards from dst, or starting at 650L forwards from s, mid is outside [500, 600) -> unreachable
        final List<Path> unreachable = tg.withComputer().V(s)
                .temporalShortestPath(org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalPathTarget.EARLIEST_ARRIVAL, 650L)
                .with(org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.ShortestPath.target,
                        org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.has("name", "dst"))
                .toList();
        assertEquals(0, unreachable.size());
        final List<Path> reachable = tg.withComputer().V(s)
                .temporalShortestPath(org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalPathTarget.EARLIEST_ARRIVAL, 100L)
                .with(org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.ShortestPath.target,
                        org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.has("name", "dst"))
                .toList();
        assertEquals(1, reachable.size());
        assertEquals(3, reachable.get(0).size());
    }

    @Test
    public void shouldDeterministicallyPruneDominatedSameSuperstepMessagesInTemporalShortestPath() {
        // Regression test: two 2-hop paths arrive at hub m in the SAME superstep (s->a->m at t=200
        // and s->b->m at t=100). Downstream m->dst departs at t=300 (arrives t=350) so both would
        // yield the same final arrival time t=350 if the dominated path s->a->m (t=200) were
        // speculatively broadcast before s->b->m (t=100) was processed. Deferring edge propagation
        // until after draining the superstep message queue guarantees identical results across all worker counts.
        final TinkerGraph graph = TinkerGraph.open();
        final GraphTraversalSource g = graph.traversal();
        final Vertex s = g.addV("n").property("name", "s").next();
        final Vertex a = g.addV("n").property("name", "a").next();
        final Vertex b = g.addV("n").property("name", "b").next();
        final Vertex m = g.addV("n").property("name", "m").next();
        final Vertex dst = g.addV("n").property("name", "dst").next();
        g.addE("flight").from(s).to(a).lifetime(10L, 50L).iterate();
        g.addE("flight").from(s).to(b).lifetime(10L, 50L).iterate();
        g.addE("flight").from(a).to(m).lifetime(60L, 200L).iterate();
        g.addE("flight").from(b).to(m).lifetime(60L, 100L).iterate();
        g.addE("flight").from(m).to(dst).lifetime(300L, 350L).iterate();

        Set<List<Object>> expected = null;
        for (final int workers : new int[]{1, 2, 4, 8}) {
            final List<Path> paths = g.withComputer(org.apache.tinkerpop.gremlin.process.computer.Computer.compute().workers(workers))
                    .V(s)
                    .temporalShortestPath(TemporalPathTarget.EARLIEST_ARRIVAL, 0L)
                    .with(TemporalShortestPath.target, org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.has("name", "dst"))
                    .toList();
            assertEquals("Only the dominating causal path s->b->m->dst should survive at w=" + workers, 1, paths.size());
            final Set<List<Object>> actual = new HashSet<>();
            for (final Path p : paths) {
                actual.add(p.objects());
            }
            if (expected == null) {
                expected = actual;
            } else {
                assertEquals("Worker count " + workers + " diverged from w=1", expected, actual);
            }
            assertEquals(Arrays.asList(s, b, m, dst), paths.get(0).objects());
        }
    }

    @Test
    public void shouldMatchOltpAndStayDeterministicAcrossWorkersForAllFourTemporalPathTargets() {
        final TinkerGraph graph = TinkerGraph.open();
        final GraphTraversalSource g = graph.traversal();
        final Vertex s = g.addV("n").property("name", "s").next();
        final Vertex a = g.addV("n").property("name", "a").next();
        final Vertex b = g.addV("n").property("name", "b").next();
        final Vertex m = g.addV("n").property("name", "m").next();
        final Vertex dst = g.addV("n").property("name", "dst").next();
        // Forward: s->a [10,50], s->b [20,40], a->m [60,200], b->m [50,120], m->dst [150,250] and [220,260]
        g.addE("f").from(s).to(a).lifetime(10L, 50L).iterate();
        g.addE("f").from(s).to(b).lifetime(20L, 40L).iterate();
        g.addE("f").from(a).to(m).lifetime(60L, 200L).iterate();
        g.addE("f").from(b).to(m).lifetime(50L, 120L).iterate();
        g.addE("f").from(m).to(dst).lifetime(150L, 250L).addInterval(220L, 260L).iterate();

        for (final TemporalPathTarget target : TemporalPathTarget.values()) {
            final boolean isForward = (target == TemporalPathTarget.EARLIEST_ARRIVAL
                    || target == TemporalPathTarget.EARLIEST_DEPARTURE);
            final Vertex startV = isForward ? s : dst;
            final long initTime = isForward ? 0L : 500L;
            final org.apache.tinkerpop.gremlin.structure.Direction dir = isForward
                    ? org.apache.tinkerpop.gremlin.structure.Direction.OUT
                    : org.apache.tinkerpop.gremlin.structure.Direction.IN;

            final Map<Vertex, Long> oltp = g.V(startV).tbfs(initTime, target, dir).next();
            final Set<Object> expectedIds = new HashSet<>();
            expectedIds.add(startV.id());
            for (final Vertex v : oltp.keySet()) {
                expectedIds.add(v.id());
            }

            Set<List<Object>> refPaths = null;
            for (final int workers : new int[]{1, 2, 4, 8}) {
                final List<Path> paths = g.withComputer(org.apache.tinkerpop.gremlin.process.computer.Computer.compute().workers(workers))
                        .V(startV)
                        .temporalShortestPath(target, initTime)
                        .toList();
                final Set<Object> olapIds = new HashSet<>();
                final Set<List<Object>> pathSet = new HashSet<>();
                for (final Path p : paths) {
                    olapIds.add(((Vertex) p.get(p.size() - 1)).id());
                    pathSet.add(p.objects());
                }
                assertEquals("Reachable set mismatch for " + target + " at w=" + workers, expectedIds, olapIds);
                if (refPaths == null) {
                    refPaths = pathSet;
                } else {
                    assertEquals("Path determinism mismatch for " + target + " at w=" + workers, refPaths, pathSet);
                }
            }
        }
    }

    private static Map<String, Double> collectRanks(final GraphTraversal<Vertex, Vertex> traversal, final String prop) {
        final List<Map<String, Object>> rows = traversal
                .project("name", "rank").by("name").by(prop)
                .toList();
        final Map<String, Double> out = new HashMap<>();
        for (final Map<String, Object> row : rows) {
            out.put((String) row.get("name"), ((Number) row.get("rank")).doubleValue());
        }
        return out;
    }
}
