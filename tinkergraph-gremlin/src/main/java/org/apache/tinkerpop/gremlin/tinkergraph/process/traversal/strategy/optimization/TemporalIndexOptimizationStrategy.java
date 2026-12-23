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
package org.apache.tinkerpop.gremlin.tinkergraph.process.traversal.strategy.optimization;

import org.apache.commons.configuration2.Configuration;
import org.apache.commons.configuration2.MapConfiguration;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.AllenFilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.NoOpBarrierStep;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalHelper;
import org.apache.tinkerpop.gremlin.tinkergraph.process.traversal.step.sideEffect.TinkerGraphStep;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Traversal optimization strategy that routes temporal interval predicates ({@link AllenFilterStep},
 * {@link org.apache.tinkerpop.gremlin.process.traversal.TemporalP}, convex {@code TemporalP.between}, and
 * leading {@code atTime}/{@code window} steps) to {@link org.apache.tinkerpop.gremlin.tinkergraph.structure.TemporalTinkerIndex}
 * using cost-based candidate-work estimation.
 *
 * <p>When {@code costBased} is enabled (the default), {@link TinkerGraphStep} estimates the exact number of
 * interval-index entries {@code R_cand} each eligible predicate would visit in O(log M) time via order-statistic
 * augmentation on {@link org.apache.tinkerpop.gremlin.tinkergraph.structure.IntervalTree}, selects the lowest-cost
 * predicate, and chooses index probing over a pushed-down sequential scan iff
 * {@code R_cand * (intervalCost + costRatio * log2(max(M, 2)) / k) < N_elem}, where {@code M} is the total
 * number of indexed interval entries, {@code k = M / N_idx} the mean interval multiplicity,
 * {@code intervalCost} ({@code c_iv}, default {@code 0.16}) the cost of visiting one interval entry and
 * {@code costRatio} ({@code c_step}, default {@code 0.17}) the per-tree-level cost of materializing one
 * distinct candidate element, both relative to evaluating one element in a sequential scan.</p>
 *
 * @author Alexandros Spitalas
 */
public final class TemporalIndexOptimizationStrategy
        extends AbstractTraversalStrategy<TraversalStrategy.ProviderOptimizationStrategy>
        implements TraversalStrategy.ProviderOptimizationStrategy {

    public static final String COST_BASED = "costBased";
    public static final String COST_RATIO = "costRatio";
    public static final String INTERVAL_COST = "intervalCost";
    public static final double DEFAULT_COST_RATIO = 0.17d;
    public static final double DEFAULT_INTERVAL_COST = 0.16d;

    private static final TemporalIndexOptimizationStrategy INSTANCE =
            new TemporalIndexOptimizationStrategy(true, DEFAULT_COST_RATIO, DEFAULT_INTERVAL_COST);

    private final boolean costBased;
    private final double costRatio;
    private final double intervalCost;

    private TemporalIndexOptimizationStrategy(final boolean costBased, final double costRatio, final double intervalCost) {
        if (costRatio <= 0.0d || Double.isNaN(costRatio) || Double.isInfinite(costRatio)) {
            throw new IllegalArgumentException("costRatio must be a positive finite number: " + costRatio);
        }
        if (intervalCost < 0.0d || Double.isNaN(intervalCost) || Double.isInfinite(intervalCost)) {
            throw new IllegalArgumentException("intervalCost must be a non-negative finite number: " + intervalCost);
        }
        this.costBased = costBased;
        this.costRatio = costRatio;
        this.intervalCost = intervalCost;
    }

    private static boolean isDefault(final boolean cb, final double cr, final double ic) {
        return cb && Double.compare(cr, DEFAULT_COST_RATIO) == 0 && Double.compare(ic, DEFAULT_INTERVAL_COST) == 0;
    }

    public boolean isCostBased() {
        return this.costBased;
    }

    public double getCostRatio() {
        return this.costRatio;
    }

    public double getIntervalCost() {
        return this.intervalCost;
    }

    @Override
    public Set<Class<? extends ProviderOptimizationStrategy>> applyPrior() {
        return Collections.singleton(TinkerGraphStepStrategy.class);
    }

    @Override
    public void apply(final Traversal.Admin<?, ?> traversal) {
        if (TraversalHelper.onGraphComputer(traversal))
            return;

        for (final TinkerGraphStep<?, ?> tinkerGraphStep : TraversalHelper.getStepsOfClass(TinkerGraphStep.class, traversal)) {
            tinkerGraphStep.enableTemporalIndex(this.costBased, this.costRatio, this.intervalCost);
            Step<?, ?> currentStep = tinkerGraphStep.getNextStep();
            while (currentStep instanceof AllenFilterStep || currentStep instanceof HasStep || currentStep instanceof NoOpBarrierStep) {
                final Step<?, ?> nextStep = currentStep.getNextStep();
                if (currentStep instanceof AllenFilterStep) {
                    tinkerGraphStep.addAllenFilterStep((AllenFilterStep) currentStep);
                    TraversalHelper.copyLabels(currentStep, currentStep.getPreviousStep(), false);
                    traversal.removeStep(currentStep);
                }
                currentStep = nextStep;
            }
        }
    }

    @Override
    public Configuration getConfiguration() {
        final Map<String, Object> map = new HashMap<>();
        map.put(COST_BASED, this.costBased);
        map.put(COST_RATIO, this.costRatio);
        map.put(INTERVAL_COST, this.intervalCost);
        return new MapConfiguration(map);
    }

    public static TemporalIndexOptimizationStrategy create(final Configuration configuration) {
        final boolean cb = configuration.getBoolean(COST_BASED, true);
        final double cr = configuration.getDouble(COST_RATIO, DEFAULT_COST_RATIO);
        final double ic = configuration.getDouble(INTERVAL_COST, DEFAULT_INTERVAL_COST);
        return isDefault(cb, cr, ic) ? INSTANCE : new TemporalIndexOptimizationStrategy(cb, cr, ic);
    }

    public static TemporalIndexOptimizationStrategy instance() {
        return INSTANCE;
    }

    public static Builder build() {
        return new Builder();
    }

    public static final class Builder {
        private boolean costBased = true;
        private double costRatio = DEFAULT_COST_RATIO;
        private double intervalCost = DEFAULT_INTERVAL_COST;

        private Builder() {}

        public Builder costBased(final boolean costBased) {
            this.costBased = costBased;
            return this;
        }

        public Builder costRatio(final double costRatio) {
            this.costRatio = costRatio;
            return this;
        }

        public Builder intervalCost(final double intervalCost) {
            this.intervalCost = intervalCost;
            return this;
        }

        public TemporalIndexOptimizationStrategy create() {
            return isDefault(this.costBased, this.costRatio, this.intervalCost)
                    ? INSTANCE
                    : new TemporalIndexOptimizationStrategy(this.costBased, this.costRatio, this.intervalCost);
        }
    }
}
