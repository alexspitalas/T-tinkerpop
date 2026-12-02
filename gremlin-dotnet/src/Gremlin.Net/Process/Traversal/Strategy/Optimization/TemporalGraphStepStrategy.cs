#region License

/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

#endregion

namespace Gremlin.Net.Process.Traversal.Strategy.Optimization
{
    /// <summary>
    ///     Folds temporal Allen filter steps into <c>GraphStep</c> and <c>VertexStep</c> for index pushdown and early filtering.
    /// </summary>
    public class TemporalGraphStepStrategy : AbstractTraversalStrategy
    {
        private const string JavaFqcn = OptimizationNamespace + nameof(TemporalGraphStepStrategy);

        /// <summary>
        ///     Initializes a new instance of the <see cref="TemporalGraphStepStrategy" /> class.
        /// </summary>
        public TemporalGraphStepStrategy() : base(JavaFqcn)
        {
        }
    }
}
