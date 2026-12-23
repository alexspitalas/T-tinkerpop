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

import org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer;
import org.apache.tinkerpop.gremlin.structure.Element;

import java.util.List;

/**
 * Provider-agnostic cardinality estimator SPI consulted by {@link ExternalTemporalRangeIndexStrategy}
 * before injecting scalar bounding-box range pre-filters for an external index (e.g., JanusGraph +
 * Lucene / Elasticsearch). Returning an estimated hit count allows the optimizer to skip external
 * range-index pushdown on high-cardinality or temporally skewed queries that would otherwise incur
 * deep-pagination or secondary-index lookup cliffs.
 */
@FunctionalInterface
public interface ExternalTemporalCardinalityEstimator {

    /**
     * Estimates the number of elements of {@code elementClass} satisfying all injected scalar
     * bounding-box predicates in {@code bounds}.
     *
     * @param elementClass target element class ({@code Vertex.class} or {@code Edge.class})
     * @param bounds       conjunction of scalar bounding-box {@link HasContainer}s to be pushed down
     * @return non-negative estimated hit count, or {@code -1L} if no estimate is available
     */
    long estimateCandidates(Class<? extends Element> elementClass, List<HasContainer> bounds);

    /**
     * Optional total observed population count for {@code elementClass}. Used only when a fractional
     * selectivity cutoff is configured alongside absolute hit-count limits.
     *
     * @return non-negative population count, or {@code -1L} if unknown
     */
    default long getPopulationCount(final Class<? extends Element> elementClass) {
        return -1L;
    }
}
