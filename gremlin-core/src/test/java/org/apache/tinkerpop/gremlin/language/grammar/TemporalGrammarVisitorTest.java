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
package org.apache.tinkerpop.gremlin.language.grammar;

import org.apache.tinkerpop.gremlin.jsr223.GremlinLangScriptEngine;
import org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalPathTarget;
import org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.TemporalShortestPath;
import org.apache.tinkerpop.gremlin.process.traversal.Bytecode;
import org.apache.tinkerpop.gremlin.process.traversal.Temporal;
import org.apache.tinkerpop.gremlin.process.traversal.TemporalP;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.TemporalPageRank;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.TemporalOptions;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.optimization.TemporalGraphStepStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.optimization.TemporalGraphViewStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.translator.GroovyTranslator;
import org.apache.tinkerpop.gremlin.structure.Direction;
import org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedIntervalRelation;
import org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedRelation;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;
import org.apache.tinkerpop.gremlin.structure.util.ElementHelper;
import org.apache.tinkerpop.gremlin.structure.util.empty.EmptyGraph;
import org.junit.Test;

import javax.script.Bindings;
import javax.script.SimpleBindings;
import java.util.Arrays;
import java.util.Date;

import static org.junit.Assert.assertEquals;

public class TemporalGrammarVisitorTest {

    private static final GraphTraversalSource g = EmptyGraph.instance().traversal();
    private static final GroovyTranslator langTranslator =
            GroovyTranslator.of("g", new GroovyTranslator.LanguageTypeTranslator(false));

    private static Bytecode parseBytecode(final String query) {
        final Traversal<?, ?> t = (Traversal<?, ?>) GremlinQueryParser.parse(query, new GremlinAntlrToJava(g));
        return t.asAdmin().getBytecode();
    }

    @Test
    public void shouldParseLifetimeMutationAndGetterSteps() {
        assertEquals(g.addV("person").lifetime(100L, 200L).asAdmin().getBytecode(),
                parseBytecode("g.addV('person').lifetime(100L, 200L)"));
        assertEquals(g.addV("person").lifetime(Lifetime.fromTemporalIntervals("100:200,300:400")).asAdmin().getBytecode(),
                parseBytecode("g.addV('person').lifetime(Lifetime.fromTemporalIntervals('100:200,300:400'))"));
        assertEquals(g.V().lifetimeProperty("role", "dev", 100L, 200L).asAdmin().getBytecode(),
                parseBytecode("g.V().lifetimeProperty('role', 'dev', 100L, 200L)"));
        assertEquals(g.V().lifetimeProperty("role", 100L, 200L).asAdmin().getBytecode(),
                parseBytecode("g.V().lifetimeProperty('role', 100L, 200L)"));
        assertEquals(g.V().addInterval(300L, 400L).asAdmin().getBytecode(),
                parseBytecode("g.V().addInterval(300L, 400L)"));
        assertEquals(g.V().dropInterval(150L, 180L).asAdmin().getBytecode(),
                parseBytecode("g.V().dropInterval(150L, 180L)"));
        assertEquals(g.V().dropInterval(150L, 180L, Lifetime.DropMode.HARD).asAdmin().getBytecode(),
                parseBytecode("g.V().dropInterval(150L, 180L, Lifetime.DropMode.HARD)"));
        assertEquals(g.V().dropInterval(150L, 180L, Lifetime.DropMode.SOFT).asAdmin().getBytecode(),
                parseBytecode("g.V().dropInterval(150L, 180L, DropMode.SOFT)"));
        assertEquals(g.V().getStartTime().asAdmin().getBytecode(), parseBytecode("g.V().getStartTime()"));
        assertEquals(g.V().getEndTime().asAdmin().getBytecode(), parseBytecode("g.V().getEndTime()"));
        assertEquals(g.V().getLifetime().asAdmin().getBytecode(), parseBytecode("g.V().getLifetime()"));
    }

    @Test
    public void shouldParseTemporalViewsAndAllenSteps() {
        final Lifetime lt = Lifetime.fromTemporalIntervals("100:200,300:400");
        final Lifetime.Interval iv = new Lifetime.Interval(100L, 200L);

        assertEquals(g.V().atTime(150L).out("knows").asAdmin().getBytecode(),
                parseBytecode("g.V().atTime(150L).out('knows')"));
        assertEquals(g.V().window(100L, 500L).out().asAdmin().getBytecode(),
                parseBytecode("g.V().window(100L, 500L).out()"));
        assertEquals(g.V().window(lt).out().asAdmin().getBytecode(),
                parseBytecode("g.V().window(Lifetime.fromTemporalIntervals('100:200,300:400')).out()"));

        assertEquals(g.V().temporalBefore(iv).with(TemporalOptions.quantifier, Temporal.Quantifier.ANY).asAdmin().getBytecode(),
                parseBytecode("g.V().temporalBefore(new Lifetime.Interval(100L, 200L)).with(TemporalOptions.quantifier, Temporal.Quantifier.ANY)"));
        assertEquals(g.V().temporalAfter(lt).with(Temporal.ANY).asAdmin().getBytecode(),
                parseBytecode("g.V().temporalAfter(Lifetime.fromTemporalIntervals('100:200,300:400')).with(Temporal.ANY)"));
        assertEquals(g.V().temporalMeets(iv).asAdmin().getBytecode(), parseBytecode("g.V().temporalMeets(new Interval(100L, 200L))"));
        assertEquals(g.V().temporalMetBy(iv).asAdmin().getBytecode(), parseBytecode("g.V().temporalMetBy(new Lifetime.Interval(100L, 200L))"));
        assertEquals(g.V().temporalOverlaps(lt).asAdmin().getBytecode(), parseBytecode("g.V().temporalOverlaps(Lifetime.fromTemporalIntervals('100:200,300:400'))"));
        assertEquals(g.V().temporalOverlappedBy(lt).asAdmin().getBytecode(), parseBytecode("g.V().temporalOverlappedBy(Lifetime.fromTemporalIntervals('100:200,300:400'))"));
        assertEquals(g.V().temporalStarts(iv).asAdmin().getBytecode(), parseBytecode("g.V().temporalStarts(new Lifetime.Interval(100L, 200L))"));
        assertEquals(g.V().temporalStartedBy(iv).asAdmin().getBytecode(), parseBytecode("g.V().temporalStartedBy(new Lifetime.Interval(100L, 200L))"));
        assertEquals(g.V().temporalFinishes(iv).asAdmin().getBytecode(), parseBytecode("g.V().temporalFinishes(new Lifetime.Interval(100L, 200L))"));
        assertEquals(g.V().temporalFinishedBy(iv).asAdmin().getBytecode(), parseBytecode("g.V().temporalFinishedBy(new Lifetime.Interval(100L, 200L))"));
        assertEquals(g.V().temporalDuring(lt).asAdmin().getBytecode(), parseBytecode("g.V().temporalDuring(Lifetime.fromTemporalIntervals('100:200,300:400'))"));
        assertEquals(g.V().temporalContains(lt).asAdmin().getBytecode(), parseBytecode("g.V().temporalContains(Lifetime.fromTemporalIntervals('100:200,300:400'))"));
        assertEquals(g.V().temporalEquals(lt).asAdmin().getBytecode(), parseBytecode("g.V().temporalEquals(Lifetime.fromTemporalIntervals('100:200,300:400'))"));
        assertEquals(g.V().temporalIntersects(lt).asAdmin().getBytecode(), parseBytecode("g.V().temporalIntersects(Lifetime.fromTemporalIntervals('100:200,300:400'))"));
        assertEquals(g.V().temporalDisjoint(lt).asAdmin().getBytecode(), parseBytecode("g.V().temporalDisjoint(Lifetime.fromTemporalIntervals('100:200,300:400'))"));
    }

    @Test
    public void shouldParseTemporalPredicatesAndLigozatLiterals() {
        final Lifetime lt = Lifetime.from(100L, 200L);
        assertEquals(g.V().where(TemporalP.overlaps("a").any().negate()).asAdmin().getBytecode(),
                parseBytecode("g.V().where(TemporalP.overlaps('a').any().negate())"));
        assertEquals(g.V().where(TemporalP.eq(lt).all()).asAdmin().getBytecode(),
                parseBytecode("g.V().where(TemporalP.eq(Lifetime.from(100L, 200L)).all())"));
        assertEquals(g.V().where(TemporalP.starts("a").transpose()).asAdmin().getBytecode(),
                parseBytecode("g.V().where(TemporalP.starts('a').transpose())"));
        assertEquals(g.V().where(TemporalP.between(Temporal.precedes, Temporal.meets, "a")).asAdmin().getBytecode(),
                parseBytecode("g.V().where(TemporalP.between(Temporal.precedes, Temporal.meets, 'a'))"));
        assertEquals(g.V().where(TemporalP.generalized("a", GeneralizedRelation.of(2, 0, 2, 2, 4))).asAdmin().getBytecode(),
                parseBytecode("g.V().where(TemporalP.generalized('a', GeneralizedRelation.of(2, 0, 2, 2, 4)))"));
        assertEquals(g.V().where(TemporalP.generalized("a", new GeneralizedIntervalRelation(GeneralizedRelation.ALLEN_STARTS, GeneralizedRelation.ALLEN_FINISHES))).asAdmin().getBytecode(),
                parseBytecode("g.V().where(TemporalP.generalized('a', new GeneralizedIntervalRelation(GeneralizedRelation.ALLEN_STARTS, GeneralizedRelation.ALLEN_FINISHES)))"));
        assertEquals(g.V().where(TemporalP.anyGeneralized("a", GeneralizedIntervalRelation.ALLEN_ENCLOSED_BY)).asAdmin().getBytecode(),
                parseBytecode("g.V().where(TemporalP.anyGeneralized('a', GeneralizedIntervalRelation.ALLEN_ENCLOSED_BY))"));
        assertEquals(g.V().where(TemporalP.not(Temporal.precedes, "a")).asAdmin().getBytecode(),
                parseBytecode("g.V().where(TemporalP.not(Temporal.precedes, 'a'))"));
        assertEquals(g.V().where(TemporalP.notAny(Temporal.meets, "a")).asAdmin().getBytecode(),
                parseBytecode("g.V().where(TemporalP.notAny(Temporal.meets, 'a'))"));
    }

    @Test
    public void shouldParseTemporalPathsAnalyticsAndStrategies() {
        assertEquals(g.V().continuousPath("knows", "created").asAdmin().getBytecode(),
                parseBytecode("g.V().continuousPath('knows', 'created')"));
        assertEquals(g.V().sequentialPath("knows").asAdmin().getBytecode(),
                parseBytecode("g.V().sequentialPath('knows')"));
        assertEquals(g.V().sequentialPath(10L, 100L, "knows").asAdmin().getBytecode(),
                parseBytecode("g.V().sequentialPath(10L, 100L, 'knows')"));
        assertEquals(g.V().pairwiseContinuousPath("knows").asAdmin().getBytecode(),
                parseBytecode("g.V().pairwiseContinuousPath('knows')"));
        assertEquals(g.V().pairwiseContinuousPath(true, "knows").asAdmin().getBytecode(),
                parseBytecode("g.V().pairwiseContinuousPath(true, 'knows')"));

        assertEquals(g.V().temporalPageRank()
                        .with(TemporalPageRank.alpha, 0.85d)
                        .with(TemporalPageRank.beta, 0.5d)
                        .with(TemporalPageRank.normalize, true)
                        .with(TemporalPageRank.propertyName, "pr")
                        .with(TemporalPageRank.bucketMillis, 50L).asAdmin().getBytecode(),
                parseBytecode("g.V().temporalPageRank().with(TemporalPageRank.alpha, 0.85d).with(TemporalPageRank.beta, 0.5d).with(TemporalPageRank.normalize, true).with(TemporalPageRank.propertyName, 'pr').with(TemporalPageRank.bucketMillis, 50L)"));

        assertEquals(g.V().tbfs(TemporalPathTarget.EARLIEST_ARRIVAL, 1000L).asAdmin().getBytecode(),
                parseBytecode("g.V().tbfs(TemporalPathTarget.EARLIEST_ARRIVAL, 1000L)"));
        assertEquals(g.V().tbfs(1000L, TemporalPathTarget.LATEST_DEPARTURE, Direction.IN, "knows").asAdmin().getBytecode(),
                parseBytecode("g.V().tbfs(1000L, TemporalPathTarget.LATEST_DEPARTURE, Direction.IN, 'knows')"));

        assertEquals(g.V().temporalShortestPath()
                        .with(TemporalShortestPath.target, TemporalPathTarget.EARLIEST_ARRIVAL)
                        .with(TemporalShortestPath.initialTime, 1000L)
                        .with(TemporalShortestPath.maxDistance, 3)
                        .with(TemporalShortestPath.includeEdges, true).asAdmin().getBytecode(),
                parseBytecode("g.V().temporalShortestPath().with(TemporalShortestPath.target, TemporalPathTarget.EARLIEST_ARRIVAL).with(TemporalShortestPath.initialTime, 1000L).with(TemporalShortestPath.maxDistance, 3).with(TemporalShortestPath.includeEdges, true)"));
        assertEquals(g.V().temporalShortestPath(TemporalPathTarget.EARLIEST_ARRIVAL, 1000L).asAdmin().getBytecode(),
                parseBytecode("g.V().temporalShortestPath(TemporalPathTarget.EARLIEST_ARRIVAL, 1000L)"));

        assertEquals(g.withStrategies(TemporalGraphViewStrategy.instance(), TemporalGraphStepStrategy.instance()).V().asAdmin().getBytecode(),
                parseBytecode("g.withStrategies(TemporalGraphViewStrategy, TemporalGraphStepStrategy).V()"));
        assertEquals(g.withStrategies(TemporalGraphViewStrategy.instance()).V().asAdmin().getBytecode(),
                parseBytecode("g.withStrategies(TemporalGraphViewStrategy.instance()).V()"));
    }

    @Test
    public void shouldRoundTripLanguageTranslatorThroughGrammarParser() {
        final Lifetime multi = Lifetime.from(Arrays.asList(
                new Lifetime.Interval(100L, 200L),
                new Lifetime.Interval(300L, 400L)));
        final GraphTraversal<?, ?>[] traversals = new GraphTraversal<?, ?>[]{
                g.withStrategies(TemporalGraphViewStrategy.instance(), TemporalGraphStepStrategy.instance())
                        .V().window(multi).temporalOverlaps(new Lifetime.Interval(150L, 350L)),
                g.V().addInterval(100L, 200L).dropInterval(120L, 140L, Lifetime.DropMode.HARD),
                g.V().where(TemporalP.precedes(multi).any().negate()),
                g.V().where(TemporalP.generalized("a", GeneralizedRelation.of(2, 0, 2, 2, 4))),
                g.V().where(TemporalP.generalized("a", GeneralizedIntervalRelation.ALLEN_ENCLOSED_BY)),
                g.V().where(TemporalP.generalized("a", GeneralizedIntervalRelation.empty(2, 2))),
                g.V().sequentialPath(10L, 50L, "knows").pairwiseContinuousPath(true, "created"),
                g.V().tbfs(1000L, TemporalPathTarget.EARLIEST_ARRIVAL, Direction.OUT, "knows"),
                g.V().temporalShortestPath(TemporalPathTarget.LATEST_DEPARTURE, 5000L)
        };

        for (final GraphTraversal<?, ?> original : traversals) {
            final Bytecode expected = original.asAdmin().getBytecode();
            final String script = langTranslator.translate(expected).getScript();
            assertEquals("Round-trip failed for script: " + script, expected, parseBytecode(script));
        }
    }

    @Test
    public void shouldEvaluateTemporalScriptWithBindingsViaGremlinLangScriptEngine() throws Exception {
        final GremlinLangScriptEngine engine = new GremlinLangScriptEngine();
        final Bindings bindings = new SimpleBindings();
        bindings.put("g", g);
        bindings.put("w", Lifetime.from(100L, 200L));
        bindings.put("t0", new Date(1000L));
        bindings.put("tgt", TemporalPathTarget.EARLIEST_ARRIVAL);
        bindings.put("dm", Lifetime.DropMode.HARD);
        bindings.put("rel", GeneralizedRelation.ALLEN_OVERLAPS);

        final Traversal.Admin<?, ?> t1 = (Traversal.Admin<?, ?>) engine.eval(
                "g.V().window(w).dropInterval(110L, 120L, dm).where(TemporalP.generalized('a', rel)).tbfs(tgt, t0)", bindings);
        final Bytecode expected = g.V().window(Lifetime.from(100L, 200L))
                .dropInterval(110L, 120L, Lifetime.DropMode.HARD)
                .where(TemporalP.generalized("a", GeneralizedRelation.ALLEN_OVERLAPS))
                .tbfs(TemporalPathTarget.EARLIEST_ARRIVAL, new Date(1000L))
                .asAdmin().getBytecode();
        assertEquals(expected, t1.getBytecode());
    }

    @Test(expected = GremlinParserException.class)
    public void shouldRejectAnyModifierOnNonTemporalPredicate() {
        GremlinQueryParser.parse("g.V().has('age', P.gt(10).any())", new GremlinAntlrToJava(g));
    }

    @Test(expected = GremlinParserException.class)
    public void shouldRejectNonIntervalListInLifetimeFrom() {
        GremlinQueryParser.parse("g.V().window(Lifetime.from([100, 200]))", new GremlinAntlrToJava(g));
    }

    @Test
    public void shouldParseIsoStringInitialTimeAndReferenceVertexTemporalEquals() {
        final long expectedMillis = Lifetime.toTemporalMillis("2020-01-01T00:00:00Z");
        assertEquals(g.V().tbfs(TemporalPathTarget.EARLIEST_ARRIVAL, expectedMillis).asAdmin().getBytecode(),
                parseBytecode("g.V().tbfs(TemporalPathTarget.EARLIEST_ARRIVAL, '2020-01-01T00:00:00Z')"));
        assertEquals(g.V().temporalShortestPath(TemporalPathTarget.EARLIEST_ARRIVAL, expectedMillis).asAdmin().getBytecode(),
                parseBytecode("g.V().temporalShortestPath(TemporalPathTarget.EARLIEST_ARRIVAL, '2020-01-01T00:00:00Z')"));
        final Bytecode refEqBc = parseBytecode("g.V().temporalEquals(new Vertex(3, 'software'))");
        assertEquals(1, refEqBc.getStepInstructions().stream().filter(i -> "temporalEquals".equals(i.getOperator())).count());
    }
}
