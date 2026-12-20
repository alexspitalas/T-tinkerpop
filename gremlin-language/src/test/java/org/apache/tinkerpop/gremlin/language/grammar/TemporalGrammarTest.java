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

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.Arrays;

@RunWith(Parameterized.class)
public class TemporalGrammarTest extends AbstractGrammarTest {

    @Parameterized.Parameters(name = "{0}")
    public static Iterable<String> queries() {
        return Arrays.asList(
                // Lifetime mutation and getters
                "g.addV('person').lifetime(100L, 200L)",
                "g.addV('person').lifetime(datetime('2023-01-01T00:00:00Z'), datetime('2023-12-31T00:00:00Z'))",
                "g.addV('person').lifetime(Lifetime.fromTemporalIntervals('100:200,300:400'))",
                "g.addV('person').lifetime(Lifetime.UNBOUNDED)",
                "g.addV('person').lifetime(Lifetime.empty())",
                "g.addV('person').lifetime(Lifetime.from([new Lifetime.Interval(100L, 200L), new Interval(300L, 400L)]))",
                "g.V().lifetimeProperty('role', 'dev', 100L, 200L)",
                "g.V().lifetimeProperty('role', 100L, 200L)",
                "g.V().addInterval(300L, 400L)",
                "g.V().dropInterval(150L, 180L)",
                "g.V().dropInterval(150L, 180L, DropMode.SOFT)",
                "g.V().dropInterval(150L, 180L, Lifetime.DropMode.HARD)",
                "g.V().dropInterval(150L, 180L, HARD)",
                "g.V().getStartTime()",
                "g.V().getEndTime()",
                "g.V().getLifetime()",
                // Temporal views
                "g.V().atTime(150L).out('knows')",
                "g.V().atTime(datetime('2023-06-01T00:00:00Z')).values('name')",
                "g.V().window(100L, 500L).out()",
                "g.V().window(Lifetime.fromTemporalIntervals('100:200,300:400')).out()",
                // All 15 Allen & set filter steps
                "g.V().temporalBefore(Lifetime.from(100L, 200L))",
                "g.V().temporalAfter(Lifetime.from(100L, 200L))",
                "g.V().temporalMeets(new Lifetime.Interval(100L, 200L))",
                "g.V().temporalMetBy(new Interval(100L, 200L))",
                "g.V().temporalOverlaps(Lifetime.fromTemporalIntervals('100:200'))",
                "g.V().temporalOverlappedBy(Lifetime.from(100L, 200L))",
                "g.V().temporalStarts(Lifetime.from(100L, 200L))",
                "g.V().temporalStartedBy(Lifetime.from(100L, 200L))",
                "g.V().temporalFinishes(Lifetime.from(100L, 200L))",
                "g.V().temporalFinishedBy(Lifetime.from(100L, 200L))",
                "g.V().temporalDuring(Lifetime.from(100L, 200L))",
                "g.V().temporalContains(Lifetime.from(100L, 200L))",
                "g.V().temporalEquals(Lifetime.from(100L, 200L))",
                "g.V().temporalIntersects(Lifetime.from(100L, 200L))",
                "g.V().temporalDisjoint(Lifetime.from(100L, 200L))",
                // Quantifier with() options
                "g.V().temporalBefore(Lifetime.from(100L, 200L)).with(Temporal.ANY)",
                "g.V().temporalBefore(Lifetime.from(100L, 200L)).with(TemporalOptions.ANY)",
                "g.V().temporalBefore(Lifetime.from(100L, 200L)).with(TemporalOptions.quantifier, Temporal.Quantifier.ANY)",
                "g.V().temporalBefore(Lifetime.from(100L, 200L)).with(TemporalOptions.quantifier, Quantifier.ALL)",
                "g.V().temporalBefore(Lifetime.from(100L, 200L)).with(TemporalOptions.quantifier, TemporalOptions.ANY)",
                // TemporalP predicates and modifiers
                "g.V().where(TemporalP.overlaps('a'))",
                "g.V().where(overlaps('a').any())",
                "g.V().where(TemporalP.precedes(Lifetime.from(100L, 200L)).any().negate())",
                "g.V().where(TemporalP.eq(Lifetime.from(100L, 200L)).all())",
                "g.V().where(TemporalP.starts('a').transpose())",
                "g.V().where(TemporalP.intersects('a').and(TemporalP.disjoint('b')))",
                "g.V().where(TemporalP.between(Temporal.precedes, Temporal.meets, 'a'))",
                "g.V().where(TemporalP.generalized('a', new GeneralizedRelation(2, 2, 0, 2)))",
                "g.V().where(TemporalP.generalized('a', GeneralizedRelation.of(2, 0, 2, 2, 4)))",
                "g.V().where(TemporalP.generalized('a', GeneralizedRelation.ALLEN_OVERLAPS))",
                "g.V().where(TemporalP.generalized('a', new GeneralizedIntervalRelation(GeneralizedRelation.ALLEN_STARTS, GeneralizedRelation.ALLEN_FINISHES)))",
                "g.V().where(TemporalP.generalized('a', GeneralizedIntervalRelation.ALLEN_ENCLOSED_BY))",
                "g.V().where(TemporalP.generalized('a', GeneralizedIntervalRelation.empty(2, 2)))",
                "g.V().where(TemporalP.generalized('a', GeneralizedIntervalRelation.universal(2, 2)))",
                "g.V().where(TemporalP.generalized('a', GeneralizedIntervalRelation.singleton(GeneralizedRelation.identity(2))))",
                "g.V().where(TemporalP.anyGeneralized('a', GeneralizedRelation.ALLEN_MEETS))",
                "g.V().where(TemporalP.notGeneralized('a', GeneralizedRelation.ALLEN_PRECEDES))",
                "g.V().where(TemporalP.notAnyGeneralized('a', GeneralizedRelation.ALLEN_DURING))",
                "g.V().where(TemporalP.any(Temporal.overlaps, 'a'))",
                "g.V().where(TemporalP.all(Temporal.during, 'a'))",
                "g.V().where(TemporalP.not(Temporal.precedes, 'a'))",
                "g.V().where(TemporalP.notAny(Temporal.meets, 'a'))",
                // Temporal paths and anonymous traversals
                "g.V().continuousPath('knows', 'created')",
                "g.V().continuousPath()",
                "g.V().sequentialPath('knows')",
                "g.V().sequentialPath(10L, 100L, 'knows')",
                "g.V().sequentialPath(0L, 50L)",
                "g.V().pairwiseContinuousPath('knows')",
                "g.V().pairwiseContinuousPath(true, 'knows')",
                "g.V().pairwiseContinuousPath(false)",
                "g.V().repeat(__.sequentialPath('knows').temporalDuring(Lifetime.from(0L, 1000L))).times(2)",
                // TemporalPageRank, TBFS, TemporalShortestPath
                "g.V().temporalPageRank().with(TemporalPageRank.alpha, 0.85d).with(TemporalPageRank.beta, 0.5d).with(TemporalPageRank.normalize, true).with(TemporalPageRank.propertyName, 'rank').with(TemporalPageRank.bucketMillis, 100L)",
                "g.V().tbfs(TemporalPathTarget.EARLIEST_ARRIVAL, 1000L)",
                "g.V().tbfs(LATEST_DEPARTURE, datetime('2023-06-01T00:00:00Z'))",
                "g.V().tbfs(1000L, TemporalPathTarget.EARLIEST_ARRIVAL, Direction.OUT)",
                "g.V().tbfs(1000L, TemporalPathTarget.EARLIEST_ARRIVAL, Direction.OUT, 'knows', 'created')",
                "g.V().temporalShortestPath().with(TemporalShortestPath.target, TemporalPathTarget.EARLIEST_ARRIVAL).with(TemporalShortestPath.initialTime, 1000L).with(TemporalShortestPath.maxDistance, 3).with(TemporalShortestPath.includeEdges, true).with(TemporalShortestPath.edges, Direction.OUT)",
                "g.V().temporalShortestPath().with(TemporalShortestPathVertexProgram.TARGET, 'LATEST_ARRIVAL').with(TemporalShortestPathVertexProgram.INITIAL_TIME, 5000L)",
                "g.V().temporalShortestPath(TemporalPathTarget.EARLIEST_ARRIVAL, 1000L)",
                // Temporal strategies
                "g.withStrategies(TemporalGraphViewStrategy, TemporalGraphStepStrategy).V().window(100L, 200L)",
                "g.withStrategies(TemporalGraphViewStrategy.instance(), TemporalGraphStepStrategy.instance()).V()"
        );
    }

    @Parameterized.Parameter
    public String query;

    @Test
    public void shouldParseTemporalQuery() {
        parse(query);
    }
}
