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
package org.apache.tinkerpop.gremlin.process.traversal.step.util;

import org.apache.tinkerpop.gremlin.process.traversal.Temporal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;

/**
 * Configuration options to be passed to the {@link GraphTraversal#with(String, Object)} or
 * {@link GraphTraversal#with(String)} steps on temporal interval filter steps.
 */
public final class TemporalOptions {

    private TemporalOptions() {
    }

    public static final String quantifier = Temporal.quantifier;
    public static final String ANY = Temporal.ANY;
    public static final String ALL = Temporal.ALL;
    public static final String any = Temporal.ANY;
    public static final String all = Temporal.ALL;
}
