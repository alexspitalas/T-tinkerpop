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

import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Temporal;
import org.apache.tinkerpop.gremlin.process.traversal.TemporalP;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.AllenFilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalHelper;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedIntervalRelation;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Provider-agnostic, opt-in optimization strategy that automatically injects sound outer-bounding-box
 * scalar range {@link HasStep} pre-filters ahead of exact {@link AllenFilterStep} or convex
 * {@link TemporalP} post-filters following a start {@link GraphStep}.
 *
 * <p>Because this strategy runs during the {@link OptimizationStrategy} phase (after
 * {@link TemporalAlgebraicOptimizationStrategy} and prior to external
 * {@link TraversalStrategy.ProviderOptimizationStrategy} implementations such as
 * {@code JanusGraphStepStrategy}), any unmodified TinkerPop storage provider with scalar range
 * indexes on {@code startProperty} and {@code endProperty} (e.g., JanusGraph + Apache Lucene /
 * Elasticsearch mixed range indexes) automatically folds the injected {@link HasStep}s into its
 * native storage index while retaining exact multi-interval semantics via the trailing temporal step.</p>
 *
 * <p>Soundness invariant: pre-filters are injected only when (i) the target lifetime is constant and
 * bounded, (ii) the predicate is not negated and {@link Lifetime#UNBOUNDED} does not satisfy it (so
 * untimed open-world elements without scalar bounds cannot be falsely pruned), and (iii) every element
 * satisfying the exact temporal predicate is guaranteed to satisfy the injected outer-bounding-box
 * inequalities.</p>
 */
public final class ExternalTemporalRangeIndexStrategy
        extends AbstractTraversalStrategy<TraversalStrategy.OptimizationStrategy>
        implements TraversalStrategy.OptimizationStrategy {

    private static final Set<Class<? extends OptimizationStrategy>> PRIORS = Collections.singleton(
            TemporalAlgebraicOptimizationStrategy.class);

    public static final long DEFAULT_MAX_ESTIMATED_HITS = 25_000L;

    private final String startProperty;
    private final String endProperty;
    private final boolean forVertices;
    private final boolean forEdges;
    private final boolean useDateValues;
    private final long maxQuerySpanMillis;
    private final ExternalTemporalCardinalityEstimator cardinalityEstimator;
    private final long maxEstimatedHits;
    private final double maxSelectivity;

    private ExternalTemporalRangeIndexStrategy(final Builder builder) {
        this.startProperty = builder.startProperty;
        this.endProperty = builder.endProperty;
        this.forVertices = builder.forVertices;
        this.forEdges = builder.forEdges;
        this.useDateValues = builder.useDateValues;
        this.maxQuerySpanMillis = builder.maxQuerySpanMillis;
        this.cardinalityEstimator = builder.cardinalityEstimator;
        this.maxEstimatedHits = builder.maxEstimatedHits;
        this.maxSelectivity = builder.maxSelectivity;
    }

    public static Builder build() {
        return new Builder();
    }

    public String getStartProperty() {
        return startProperty;
    }

    public String getEndProperty() {
        return endProperty;
    }

    public long getMaxQuerySpanMillis() {
        return maxQuerySpanMillis;
    }

    public ExternalTemporalCardinalityEstimator getCardinalityEstimator() {
        return cardinalityEstimator;
    }

    public long getMaxEstimatedHits() {
        return maxEstimatedHits;
    }

    public double getMaxSelectivity() {
        return maxSelectivity;
    }

    @Override
    public Set<Class<? extends OptimizationStrategy>> applyPrior() {
        return PRIORS;
    }

    @Override
    public void apply(final Traversal.Admin<?, ?> traversal) {
        if (traversal.getSteps().size() < 2) {
            return;
        }
        final Step<?, ?> first = traversal.getStartStep();
        if (!(first instanceof GraphStep)) {
            return;
        }
        final GraphStep<?, ?> graphStep = (GraphStep<?, ?>) first;
        if (!graphStep.isStartStep() || (graphStep.getIds() != null && graphStep.getIds().length > 0)) {
            return;
        }
        final Class<?> returnClass = graphStep.getReturnClass();
        if (Vertex.class.isAssignableFrom(returnClass) && !forVertices) {
            return;
        }
        if (Edge.class.isAssignableFrom(returnClass) && !forEdges) {
            return;
        }

        // Scan leading HasSteps and temporal filters directly following GraphStep.
        Step<?, ?> cursor = graphStep.getNextStep();
        while (cursor instanceof HasStep) {
            final HasStep<?> hasStep = (HasStep<?>) cursor;
            for (final HasContainer hc : hasStep.getHasContainers()) {
                if (startProperty.equals(hc.getKey()) || endProperty.equals(hc.getKey())) {
                    // Caller already supplied an explicit bounding-box range filter; do not duplicate.
                    return;
                }
            }
            // Check if this HasStep itself carries an indexable TemporalP container.
            final List<HasContainer> injected = extractPreFiltersFromHasStep(hasStep);
            if (shouldPushDown(returnClass, injected)) {
                insertBefore(traversal, hasStep, injected);
                return;
            }
            cursor = cursor.getNextStep();
        }

        if (cursor instanceof AllenFilterStep) {
            final AllenFilterStep<?, ?> allenStep = (AllenFilterStep<?, ?>) cursor;
            final List<HasContainer> injected = extractPreFiltersFromAllen(allenStep);
            if (shouldPushDown(returnClass, injected)) {
                insertBefore(traversal, allenStep, injected);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private boolean shouldPushDown(final Class<?> returnClass, final List<HasContainer> injected) {
        if (injected == null || injected.isEmpty()) {
            return false;
        }
        if (cardinalityEstimator == null) {
            return true;
        }
        final Class<? extends Element> elemClass = (Class<? extends Element>) returnClass;
        final long estHits = cardinalityEstimator.estimateCandidates(elemClass, injected);
        if (estHits < 0L) {
            return true;
        }
        if (estHits > maxEstimatedHits) {
            return false;
        }
        if (maxSelectivity < 1.0d) {
            final long pop = cardinalityEstimator.getPopulationCount(elemClass);
            if (pop > 0L && ((double) estHits / (double) pop) > maxSelectivity) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void insertBefore(final Traversal.Admin<?, ?> traversal,
                              final Step<?, ?> anchor,
                              final List<HasContainer> containers) {
        final HasStep preFilter = new HasStep(traversal, containers.toArray(new HasContainer[0]));
        TraversalHelper.insertBeforeStep(preFilter, (Step) anchor, traversal);
    }

    private List<HasContainer> extractPreFiltersFromAllen(final AllenFilterStep<?, ?> step) {
        final Temporal rel = step.getRelation();
        if (rel == null) {
            return Collections.emptyList();
        }
        final Lifetime target = step.getTargetLifetime();
        if (target == null || target.isEmpty() || target.isUnbounded()) {
            return Collections.emptyList();
        }
        return buildPreFilters(rel, step.getQuantifier(), target);
    }

    private List<HasContainer> extractPreFiltersFromHasStep(final HasStep<?> hasStep) {
        for (final HasContainer hc : hasStep.getHasContainers()) {
            if (!(hc.getPredicate() instanceof TemporalP)) {
                continue;
            }
            final TemporalP tp = (TemporalP) hc.getPredicate();
            if (tp.isNegated()) {
                continue;
            }
            final Lifetime target = resolveConstantTarget(tp.getValue());
            if (target == null || target.isEmpty() || target.isUnbounded()) {
                continue;
            }
            final GeneralizedIntervalRelation convex = tp.getGeneralizedIntervalRelation();
            if (convex != null) {
                return buildPreFiltersForConvex(convex, tp.getQuantifier(), target);
            }
            if (tp.getBiPredicate() instanceof Temporal) {
                return buildPreFilters((Temporal) tp.getBiPredicate(), tp.getQuantifier(), target);
            }
        }
        return Collections.emptyList();
    }

    private List<HasContainer> buildPreFilters(final Temporal rel,
                                               final Temporal.Quantifier quantifier,
                                               final Lifetime target) {
        final long tMinStart = target.getStartMillis(0);
        final long tMaxEnd = target.getEndMillis(target.size() - 1);
        if (tMinStart == Long.MIN_VALUE || tMaxEnd == Long.MAX_VALUE) {
            return Collections.emptyList();
        }
        // Only push down relations that CANNOT be satisfied by Lifetime.UNBOUNDED.
        final List<HasContainer> out = new ArrayList<>(2);
        switch (rel) {
            case during:
            case starts:
            case finishes:
            case eq:
                if (exceedsMaxQuerySpan(tMinStart, tMaxEnd)) {
                    return Collections.emptyList();
                }
                if (quantifier == Temporal.Quantifier.ALL) {
                    out.add(new HasContainer(startProperty, P.gte(toPropValue(tMinStart))));
                    out.add(new HasContainer(endProperty, P.lte(toPropValue(tMaxEnd))));
                } else {
                    out.add(new HasContainer(startProperty, P.lt(toPropValue(tMaxEnd))));
                    out.add(new HasContainer(endProperty, P.gt(toPropValue(tMinStart))));
                }
                break;
            case overlaps:
            case overlappedBy:
                if (exceedsMaxQuerySpan(tMinStart, tMaxEnd)) {
                    return Collections.emptyList();
                }
                out.add(new HasContainer(startProperty, P.lt(toPropValue(tMaxEnd))));
                out.add(new HasContainer(endProperty, P.gt(toPropValue(tMinStart))));
                break;
            case precedes:
                if (quantifier == Temporal.Quantifier.ALL) {
                    out.add(new HasContainer(endProperty, P.lt(toPropValue(tMinStart))));
                } else {
                    final long maxTargetStart = target.getStartMillis(target.size() - 1);
                    out.add(new HasContainer(startProperty, P.lt(toPropValue(maxTargetStart))));
                }
                break;
            case meets:
                if (quantifier == Temporal.Quantifier.ALL) {
                    out.add(new HasContainer(endProperty, P.eq(toPropValue(tMinStart))));
                } else {
                    final long maxTargetStart = target.getStartMillis(target.size() - 1);
                    out.add(new HasContainer(startProperty, P.lt(toPropValue(maxTargetStart))));
                    out.add(new HasContainer(endProperty, P.gte(toPropValue(tMinStart))));
                }
                break;
            case succeeds:
                if (quantifier == Temporal.Quantifier.ALL) {
                    out.add(new HasContainer(startProperty, P.gt(toPropValue(tMaxEnd))));
                } else {
                    final long minTargetEnd = target.getEndMillis(0);
                    out.add(new HasContainer(endProperty, P.gt(toPropValue(minTargetEnd))));
                }
                break;
            case metBy:
                if (quantifier == Temporal.Quantifier.ALL) {
                    out.add(new HasContainer(startProperty, P.eq(toPropValue(tMaxEnd))));
                } else {
                    final long minTargetEnd = target.getEndMillis(0);
                    out.add(new HasContainer(endProperty, P.gt(toPropValue(minTargetEnd))));
                    out.add(new HasContainer(startProperty, P.lte(toPropValue(tMaxEnd))));
                }
                break;
            default:
                // contains, startedBy, finishedBy, intersects, disjoint can match UNBOUNDED; do not prune.
                return Collections.emptyList();
        }
        return out;
    }

    private List<HasContainer> buildPreFiltersForConvex(final GeneralizedIntervalRelation convex,
                                                        final Temporal.Quantifier quantifier,
                                                        final Lifetime target) {
        if (convex == null) {
            return Collections.emptyList();
        }
        final int[] low = convex.getLower().getZones();
        final int[] high = convex.getUpper().getZones();
        if (low.length != 2 || high.length != 2) {
            return Collections.emptyList();
        }
        // UNBOUNDED has zone (0, 4) against any bounded target; if (0, 4) lies in [low, high], skip.
        if (low[0] == 0 && high[1] == 4) {
            return Collections.emptyList();
        }
        final long tMinStart = target.getStartMillis(0);
        final long tMaxEnd = target.getEndMillis(target.size() - 1);
        if (tMinStart == Long.MIN_VALUE || tMaxEnd == Long.MAX_VALUE) {
            return Collections.emptyList();
        }
        // Guard two-sided bounding-box pushdown against broad query spans that cause external-index pagination cliffs.
        if (high[1] != 0 && high[0] <= 2 && low[0] != 4 && low[1] >= 2 && exceedsMaxQuerySpan(tMinStart, tMaxEnd)) {
            return Collections.emptyList();
        }
        final List<HasContainer> out = new ArrayList<>(2);
        // Zone indices for proper target [qS, qE): 0=(-inf,qS), 1={qS}, 2=(qS,qE), 3={qE}, 4=(qE,+inf).
        if (high[1] == 0) {
            // Every matching sub-interval has e_x < qS
            if (quantifier == Temporal.Quantifier.ALL) {
                out.add(new HasContainer(endProperty, P.lt(toPropValue(tMinStart))));
            } else {
                out.add(new HasContainer(startProperty, P.lt(toPropValue(target.getStartMillis(target.size() - 1)))));
            }
        } else if (high[0] <= 2) {
            // Every matching sub-interval has s_x < qE
            out.add(new HasContainer(startProperty, P.lt(toPropValue(tMaxEnd))));
            if (high[1] <= 3 && quantifier == Temporal.Quantifier.ALL) {
                out.add(new HasContainer(endProperty, P.lte(toPropValue(tMaxEnd))));
            }
        }
        if (low[0] == 4) {
            // Every matching sub-interval has s_x > qE
            if (quantifier == Temporal.Quantifier.ALL) {
                out.add(new HasContainer(startProperty, P.gt(toPropValue(tMaxEnd))));
            } else {
                out.add(new HasContainer(endProperty, P.gt(toPropValue(target.getEndMillis(0)))));
            }
        } else if (low[1] >= 2) {
            // Every matching sub-interval has e_x > qS
            out.add(new HasContainer(endProperty, P.gt(toPropValue(tMinStart))));
            if (low[0] >= 1 && quantifier == Temporal.Quantifier.ALL) {
                out.add(new HasContainer(startProperty, P.gte(toPropValue(tMinStart))));
            }
        }
        return out;
    }

    private boolean exceedsMaxQuerySpan(final long startMillis, final long endMillis) {
        if (maxQuerySpanMillis == Long.MAX_VALUE || endMillis <= startMillis) {
            return false;
        }
        final long span = endMillis - startMillis;
        return span < 0L || span > maxQuerySpanMillis;
    }

    private Object toPropValue(final long millis) {
        return useDateValues ? new Date(millis) : millis;
    }

    private static Lifetime resolveConstantTarget(final Object target) {
        if (target instanceof Lifetime) {
            return (Lifetime) target;
        } else if (target instanceof Lifetime.Interval) {
            return Lifetime.from(Collections.singletonList((Lifetime.Interval) target));
        } else if (target instanceof Element) {
            return Lifetime.fromProperties((Element) target);
        } else if (target instanceof Date) {
            final long t = ((Date) target).getTime();
            return Lifetime.from(t, t);
        }
        return null;
    }

    public static final class Builder {
        private String startProperty = Lifetime.START_TIME;
        private String endProperty = Lifetime.END_TIME;
        private boolean forVertices = true;
        private boolean forEdges = true;
        private boolean useDateValues = true;
        private long maxQuerySpanMillis = Long.MAX_VALUE;
        private ExternalTemporalCardinalityEstimator cardinalityEstimator = null;
        private long maxEstimatedHits = DEFAULT_MAX_ESTIMATED_HITS;
        private double maxSelectivity = 1.0d;

        private Builder() {}

        public Builder startProperty(final String startProperty) {
            this.startProperty = Objects.requireNonNull(startProperty);
            return this;
        }

        public Builder endProperty(final String endProperty) {
            this.endProperty = Objects.requireNonNull(endProperty);
            return this;
        }

        public Builder forVertices(final boolean forVertices) {
            this.forVertices = forVertices;
            return this;
        }

        public Builder forEdges(final boolean forEdges) {
            this.forEdges = forEdges;
            return this;
        }

        public Builder useDateValues(final boolean useDateValues) {
            this.useDateValues = useDateValues;
            return this;
        }

        /**
         * Optional bounding-box query span threshold (in milliseconds) above which two-sided range
         * pre-filters are skipped when no {@link ExternalTemporalCardinalityEstimator} is configured.
         */
        public Builder maxQuerySpanMillis(final long maxQuerySpanMillis) {
            if (maxQuerySpanMillis <= 0L) {
                throw new IllegalArgumentException("maxQuerySpanMillis must be > 0");
            }
            this.maxQuerySpanMillis = maxQuerySpanMillis;
            return this;
        }

        /**
         * Attaches a skew-immune cardinality estimator (such as {@link SampledTemporalCardinalityEstimator})
         * to guard every pushed-down bounding-box predicate against external-index pagination cliffs.
         */
        public Builder cardinalityEstimator(final ExternalTemporalCardinalityEstimator cardinalityEstimator) {
            this.cardinalityEstimator = cardinalityEstimator;
            return this;
        }

        /**
         * Maximum estimated external-index hit count above which pushdown is skipped in favor of a
         * sequential backend scan (default {@value DEFAULT_MAX_ESTIMATED_HITS}). Effective only when
         * a {@link #cardinalityEstimator(ExternalTemporalCardinalityEstimator)} is configured.
         */
        public Builder maxEstimatedHits(final long maxEstimatedHits) {
            if (maxEstimatedHits <= 0L) {
                throw new IllegalArgumentException("maxEstimatedHits must be > 0");
            }
            this.maxEstimatedHits = maxEstimatedHits;
            return this;
        }

        /**
         * Optional maximum estimated selectivity fraction {@code (0, 1]} above which pushdown is skipped.
         */
        public Builder maxSelectivity(final double maxSelectivity) {
            if (maxSelectivity <= 0.0d || maxSelectivity > 1.0d || Double.isNaN(maxSelectivity)) {
                throw new IllegalArgumentException("maxSelectivity must be in (0, 1]");
            }
            this.maxSelectivity = maxSelectivity;
            return this;
        }

        public ExternalTemporalRangeIndexStrategy create() {
            return new ExternalTemporalRangeIndexStrategy(this);
        }
    }
}
