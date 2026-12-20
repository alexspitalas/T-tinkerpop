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
package org.apache.tinkerpop.gremlin.process.computer.traversal.step.map;

import org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalShortestPathVertexProgram;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;

/**
 * Configuration options to be passed to the {@link GraphTraversal#with(String, Object)} step on
 * {@link GraphTraversal#temporalShortestPath()}.
 */
public final class TemporalShortestPath {

    private TemporalShortestPath() {
    }

    /**
     * Configures the {@link org.apache.tinkerpop.gremlin.process.computer.search.path.TemporalPathTarget} optimization
     * mode for temporal shortest paths.
     */
    public static final String target = TemporalShortestPathVertexProgram.TARGET;

    /**
     * Configures the initial departure/arrival reference timestamp (epoch milliseconds or temporal instant).
     */
    public static final String initialTime = TemporalShortestPathVertexProgram.INITIAL_TIME;

    /**
     * Configures the traversal used to filter target vertices.
     */
    public static final String targetVertexFilter = TemporalShortestPathVertexProgram.TARGET_VERTEX_FILTER;

    /**
     * Configures the traversal used to traverse incident edges during temporal shortest path search.
     */
    public static final String edgeTraversal = TemporalShortestPathVertexProgram.EDGE_TRAVERSAL;

    /**
     * Alias for configuring edge direction or traversal (matching {@link ShortestPath#edges}).
     */
    public static final String edges = ShortestPath.edges;

    /**
     * Configures the maximum hop distance for temporal shortest paths.
     */
    public static final String maxDistance = TemporalShortestPathVertexProgram.MAX_DISTANCE;

    /**
     * Configures whether traversed edges are included in emitted {@link org.apache.tinkerpop.gremlin.process.traversal.Path} results.
     */
    public static final String includeEdges = TemporalShortestPathVertexProgram.INCLUDE_EDGES;
}
