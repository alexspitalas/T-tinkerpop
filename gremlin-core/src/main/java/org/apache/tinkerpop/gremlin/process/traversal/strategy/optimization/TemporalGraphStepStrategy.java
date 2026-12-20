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

import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.AllenFilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.NoOpBarrierStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.finalization.ProfileStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalHelper;

import java.util.Collections;
import java.util.Set;

/**
 * Folds {@link AllenFilterStep} directly into preceding {@link GraphStep} and {@link VertexStep} steps that opt in
 * via {@code supportsAllenFilterPushdown()}, evaluating temporal filter conditions directly at the storage iterator
 * level before wrapping elements into {@link org.apache.tinkerpop.gremlin.process.traversal.Traverser} objects.
 *
 * <p>Runs in the {@link FinalizationStrategy} phase (after all {@link ProviderOptimizationStrategy} rewrites and
 * before {@link ProfileStrategy}) so unmodified third-party providers (e.g., JanusGraph) never silently lose folded
 * temporal filters when replacing {@link GraphStep} or {@link VertexStep} with provider-specific steps.</p>
 *
 * @author Alexandros Spitalas
 */
public final class TemporalGraphStepStrategy
        extends AbstractTraversalStrategy<TraversalStrategy.FinalizationStrategy>
        implements TraversalStrategy.FinalizationStrategy {

    private static final TemporalGraphStepStrategy INSTANCE = new TemporalGraphStepStrategy();
    private static final Set<Class<? extends FinalizationStrategy>> POSTS =
            Collections.singleton(ProfileStrategy.class);

    private TemporalGraphStepStrategy() {}

    @Override
    public void apply(final Traversal.Admin<?, ?> traversal) {
        if (TraversalHelper.onGraphComputer(traversal))
            return;

        // Fold AllenFilterStep into preceding GraphStep if the step supports pushdown
        for (final GraphStep originalGraphStep : TraversalHelper.getStepsOfAssignableClass(GraphStep.class, traversal)) {
            if (!originalGraphStep.supportsAllenFilterPushdown())
                continue;
            Step<?, ?> currentStep = originalGraphStep.getNextStep();
            while (currentStep instanceof AllenFilterStep || currentStep instanceof HasStep || currentStep instanceof NoOpBarrierStep) {
                final Step<?, ?> nextStep = currentStep.getNextStep();
                if (currentStep instanceof AllenFilterStep) {
                    originalGraphStep.addAllenFilterStep((AllenFilterStep) currentStep);
                    TraversalHelper.copyLabels(currentStep, currentStep.getPreviousStep(), false);
                    traversal.removeStep(currentStep);
                }
                currentStep = nextStep;
            }
        }

        // Fold AllenFilterStep into preceding VertexStep if the step supports pushdown
        for (final VertexStep originalVertexStep : TraversalHelper.getStepsOfAssignableClass(VertexStep.class, traversal)) {
            if (!originalVertexStep.supportsAllenFilterPushdown())
                continue;
            Step<?, ?> currentStep = originalVertexStep.getNextStep();
            while (currentStep instanceof AllenFilterStep || currentStep instanceof HasStep || currentStep instanceof NoOpBarrierStep) {
                final Step<?, ?> nextStep = currentStep.getNextStep();
                if (currentStep instanceof AllenFilterStep) {
                    originalVertexStep.addAllenFilterStep((AllenFilterStep) currentStep);
                    TraversalHelper.copyLabels(currentStep, currentStep.getPreviousStep(), false);
                    traversal.removeStep(currentStep);
                }
                currentStep = nextStep;
            }
        }
    }

    @Override
    public Set<Class<? extends FinalizationStrategy>> applyPost() {
        return POSTS;
    }

    public static TemporalGraphStepStrategy instance() {
        return INSTANCE;
    }

    private Object readResolve() {
        return INSTANCE;
    }
}
