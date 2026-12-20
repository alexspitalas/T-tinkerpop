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
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.FilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.NoneStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.OrStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GetLifetimeStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.sideEffect.InjectStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalHelper;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedIntervalRelation;
import org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedRelation;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Compile-time algebraic optimization strategy exploiting Ligozat's distributive lattice {@code (\Pi(2, 2), <=)}
 * and quantifier-distributivity laws over multi-interval lifetimes:
 * <ol>
 *   <li><b>Convex disjunctive fusion:</b> Collapses {@link OrStep} branches of same-target {@link AllenFilterStep}
 *       (under existential {@code ANY}) or {@code TemporalP.between} predicates whose union forms an exact convex
 *       lattice interval {@code [\alpha, \beta] \subseteq \Pi(2, 2)} into a single {@code HasStep} carrying
 *       {@link TemporalP#generalized(Object, GeneralizedIntervalRelation)}, enabling {@code TinkerGraphStep} folding
 *       and convex interval-tree pushdown.</li>
 *   <li><b>Conjunctive intersection and duplicate elimination:</b> Merges consecutive same-target holistic
 *       ({@code ALL}) convex {@code TemporalP.between} filters via {@code [\alpha_1,\beta_1] \cap [\alpha_2,\beta_2]
 *       = [\sup(\alpha_1,\alpha_2), \inf(\beta_1,\beta_2)]}, eliminates duplicate {@code ALL} Allen steps, and
 *       prunes contradictory same-target {@code ALL} pairs to {@link NoneStep}. Existential ({@code ANY})
 *       conjunctions are intentionally never intersected because {@code \exists} does not distribute over
 *       {@code \land} on multi-interval lifetimes.</li>
 *   <li><b>Cross-target compile-time unsatisfiability pruning:</b> Detects unsatisfiable runs of consecutive
 *       {@code ALL} temporal filters against constant targets using sound outer-endpoint envelope bounds (valid
 *       for arbitrary multi-interval lifetimes) and Ligozat's closed-form composition ({@code I_1^t ; I_2}) for
 *       {@code \Pi(2, 2)} convex predicates, replacing provably empty pipelines with {@link NoneStep}.</li>
 * </ol>
 */
public final class TemporalAlgebraicOptimizationStrategy
        extends AbstractTraversalStrategy<TraversalStrategy.OptimizationStrategy>
        implements TraversalStrategy.OptimizationStrategy {

    private static final TemporalAlgebraicOptimizationStrategy INSTANCE = new TemporalAlgebraicOptimizationStrategy();

    private static final Set<Class<? extends OptimizationStrategy>> PRIORS = new HashSet<>(Arrays.asList(
            InlineFilterStrategy.class,
            FilterRankingStrategy.class
    ));

    private TemporalAlgebraicOptimizationStrategy() {}

    @Override
    public Set<Class<? extends OptimizationStrategy>> applyPrior() {
        return PRIORS;
    }

    @Override
    public void apply(final Traversal.Admin<?, ?> traversal) {
        if (TraversalHelper.onGraphComputer(traversal)) {
            return;
        }
        if (TraversalHelper.hasStepOfAssignableClass(InjectStep.class, traversal)
                || TraversalHelper.hasStepOfAssignableClass(GetLifetimeStep.class, traversal)) {
            // HasStep requires Element/Property traversers; skip traversals operating on injected Lifetimes.
            applyConjunctiveOptimizations(traversal);
            return;
        }
        applyDisjunctiveConvexFusion(traversal);
        applyConjunctiveOptimizations(traversal);
    }

    /**
     * Rule 1: Fuses {@link OrStep} branches over the same proper target into a single convex
     * {@code TemporalP.between} predicate when the union of branch relations is exactly convex in {@code \Pi(2, 2)}.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void applyDisjunctiveConvexFusion(final Traversal.Admin<?, ?> traversal) {
        final List<OrStep> orSteps = new ArrayList<>(TraversalHelper.getStepsOfClass(OrStep.class, traversal));
        for (final OrStep<?> orStep : orSteps) {
            final List<? extends Traversal.Admin<?, ?>> branches = orStep.getLocalChildren();
            if (branches.size() < 2) {
                continue;
            }

            Object sharedTarget = null;
            Temporal.Quantifier sharedQuantifier = null;
            boolean sawAllenStep = false;
            final Set<GeneralizedRelation> unionAtoms = new HashSet<>();
            boolean eligible = true;

            for (final Traversal.Admin<?, ?> branch : branches) {
                final List<Step> steps = branch.getSteps();
                if (steps.size() != 1) {
                    eligible = false;
                    break;
                }
                final Step<?, ?> only = steps.get(0);
                if (only instanceof AllenFilterStep) {
                    final AllenFilterStep<?, ?> afs = (AllenFilterStep<?, ?>) only;
                    // Holistic ALL AllenFilterStep handles multi-interval lifetimes whereas TemporalP.between(ALL)
                    // operates strictly on single-interval \Pi(2,2); only ANY is sound for AllenFilterStep fusion.
                    if (afs.getQuantifier() != Temporal.Quantifier.ANY) {
                        eligible = false;
                        break;
                    }
                    final List<GeneralizedRelation> atoms = temporalToPi22Atoms(afs.getRelation());
                    if (atoms == null || !isProperTargetForPi22(afs.getReferenceTarget())) {
                        eligible = false;
                        break;
                    }
                    if (sharedTarget == null) {
                        sharedTarget = afs.getReferenceTarget();
                        sharedQuantifier = Temporal.Quantifier.ANY;
                    } else if (!targetsEqual(sharedTarget, afs.getReferenceTarget())
                            || sharedQuantifier != Temporal.Quantifier.ANY) {
                        eligible = false;
                        break;
                    }
                    sawAllenStep = true;
                    unionAtoms.addAll(atoms);
                } else if (only instanceof HasStep) {
                    final HasStep<?> hs = (HasStep<?>) only;
                    if (hs.getHasContainers().size() != 1) {
                        eligible = false;
                        break;
                    }
                    final HasContainer hc = hs.getHasContainers().get(0);
                    if (!Lifetime.TEMPORAL_INTERVALS.equals(hc.getKey()) || !(hc.getPredicate() instanceof TemporalP)) {
                        eligible = false;
                        break;
                    }
                    final TemporalP tp = (TemporalP) hc.getPredicate();
                    if (tp.isNegated()) {
                        eligible = false;
                        break;
                    }
                    final List<GeneralizedRelation> atoms;
                    if (tp.getGeneralizedIntervalRelation() != null) {
                        final GeneralizedIntervalRelation gir = tp.getGeneralizedIntervalRelation();
                        if (gir.isEmpty() || gir.getP() != 2 || gir.getQ() != 2) {
                            eligible = false;
                            break;
                        }
                        atoms = gir.toRelations();
                    } else if (tp.getBiPredicate() instanceof Temporal) {
                        if (tp.getQuantifier() != Temporal.Quantifier.ANY) {
                            eligible = false;
                            break;
                        }
                        atoms = temporalToPi22Atoms((Temporal) tp.getBiPredicate());
                        if (atoms == null || !isProperTargetForPi22(tp.getValue())) {
                            eligible = false;
                            break;
                        }
                        sawAllenStep = true;
                    } else {
                        eligible = false;
                        break;
                    }
                    if (sharedTarget == null) {
                        sharedTarget = tp.getValue();
                        sharedQuantifier = tp.getQuantifier();
                    } else if (!targetsEqual(sharedTarget, tp.getValue())
                            || sharedQuantifier != tp.getQuantifier()) {
                        eligible = false;
                        break;
                    }
                    unionAtoms.addAll(atoms);
                } else {
                    eligible = false;
                    break;
                }
            }

            if (!eligible || unionAtoms.isEmpty() || sharedTarget == null) {
                continue;
            }
            if (sawAllenStep && !isProperTargetForPi22(sharedTarget)) {
                continue;
            }

            // Compute exact lattice hull [inf(S), sup(S)] and verify exact convexity (|[\alpha, \beta]| == |S|)
            GeneralizedRelation lower = null;
            GeneralizedRelation upper = null;
            for (final GeneralizedRelation atom : unionAtoms) {
                lower = (lower == null) ? atom : lower.inf(atom);
                upper = (upper == null) ? atom : upper.sup(atom);
            }
            final GeneralizedIntervalRelation convex = new GeneralizedIntervalRelation(lower, upper);
            if (convex.toRelations().size() != unionAtoms.size()) {
                // Non-convex union: never over-approximate.
                continue;
            }

            final TemporalP fusedPredicate = sharedQuantifier == Temporal.Quantifier.ANY
                    ? TemporalP.anyGeneralized(sharedTarget, convex)
                    : TemporalP.generalized(sharedTarget, convex);
            final HasStep<?> replacement = new HasStep<>(traversal,
                    new HasContainer(Lifetime.TEMPORAL_INTERVALS, fusedPredicate));
            TraversalHelper.copyLabels(orStep, replacement, false);
            TraversalHelper.replaceStep((Step) orStep, (Step) replacement, traversal);
        }
    }

    /**
     * Rules 2 & 3: Fuses consecutive holistic ({@code ALL}) temporal filters and prunes provably
     * unsatisfiable conjunctive runs to {@link NoneStep}.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void applyConjunctiveOptimizations(final Traversal.Admin<?, ?> traversal) {
        final List<Step> steps = new ArrayList<>(traversal.getSteps());
        int i = 0;
        while (i < steps.size()) {
            if (!isTemporalAllFilterStep(steps.get(i))) {
                i++;
                continue;
            }
            int j = i + 1;
            while (j < steps.size() && isTemporalAllFilterStep(steps.get(j))) {
                j++;
            }
            if (j - i >= 2) {
                optimizeConjunctiveRun(traversal, steps.subList(i, j));
            }
            i = j;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void optimizeConjunctiveRun(final Traversal.Admin<?, ?> traversal, final List<Step> run) {
        // 1. Check cross-target & same-target unsatisfiability
        if (isConjunctiveRunUnsatisfiable(run)) {
            final Step<?, ?> first = run.get(0);
            final NoneStep<?> noneStep = new NoneStep<>(traversal);
            for (final Step<?, ?> s : run) {
                TraversalHelper.copyLabels(s, noneStep, false);
            }
            TraversalHelper.replaceStep((Step) first, (Step) noneStep, traversal);
            for (int k = 1; k < run.size(); k++) {
                traversal.removeStep(run.get(k));
            }
            shortCircuitLeadingGraphStep(traversal, noneStep);
            return;
        }

        // 2. Same-target deduplication and convex intersection fusion
        final List<Step> active = new ArrayList<>(run);
        for (int a = 0; a < active.size(); a++) {
            final Step<?, ?> sA = active.get(a);
            if (sA == null) continue;
            for (int b = a + 1; b < active.size(); b++) {
                final Step<?, ?> sB = active.get(b);
                if (sB == null) continue;

                if (sA instanceof AllenFilterStep && sB instanceof AllenFilterStep) {
                    final AllenFilterStep<?, ?> afA = (AllenFilterStep<?, ?>) sA;
                    final AllenFilterStep<?, ?> afB = (AllenFilterStep<?, ?>) sB;
                    if (afA.getRelation() == afB.getRelation()
                            && targetsEqual(afA.getReferenceTarget(), afB.getReferenceTarget())) {
                        TraversalHelper.copyLabels(afB, afA, false);
                        traversal.removeStep(afB);
                        active.set(b, null);
                    }
                } else {
                    final HasContainer hcA = extractSingleAllConvexContainer(sA);
                    final HasContainer hcB = extractSingleAllConvexContainer(sB);
                    if (hcA != null && hcB != null) {
                        final TemporalP tpA = (TemporalP) hcA.getPredicate();
                        final TemporalP tpB = (TemporalP) hcB.getPredicate();
                        if (targetsEqual(tpA.getValue(), tpB.getValue())) {
                            final GeneralizedIntervalRelation inter = tpA.getGeneralizedIntervalRelation()
                                    .intersect(tpB.getGeneralizedIntervalRelation());
                            if (inter.isEmpty()) {
                                final NoneStep<?> noneStep = new NoneStep<>(traversal);
                                for (final Step<?, ?> s : active) {
                                    if (s != null) TraversalHelper.copyLabels(s, noneStep, false);
                                }
                                TraversalHelper.replaceStep((Step) sA, (Step) noneStep, traversal);
                                for (final Step<?, ?> s : active) {
                                    if (s != null && s != sA) traversal.removeStep(s);
                                }
                                shortCircuitLeadingGraphStep(traversal, noneStep);
                                return;
                            }
                            final HasStep<?> fused = new HasStep<>(traversal,
                                    new HasContainer(Lifetime.TEMPORAL_INTERVALS, TemporalP.generalized(tpA.getValue(), inter)));
                            TraversalHelper.copyLabels(sA, fused, false);
                            TraversalHelper.copyLabels(sB, fused, false);
                            TraversalHelper.replaceStep((Step) sA, (Step) fused, traversal);
                            traversal.removeStep(sB);
                            active.set(a, fused);
                            active.set(b, null);
                            break;
                        }
                    }
                }
            }
        }
    }

    /**
     * When a provably unsatisfiable {@link NoneStep} is preceded solely by side-effect-free filter steps
     * back to a start {@link GraphStep}, replaces the start {@link GraphStep} (and intermediate pure filters)
     * with an empty {@link InjectStep} so every storage provider skips scanning elements entirely in O(1) time
     * without relying on nullable {@code GraphStep.getIds()}.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void shortCircuitLeadingGraphStep(final Traversal.Admin<?, ?> traversal, final Step<?, ?> noneStep) {
        final List<Step<?, ?>> removableFilters = new ArrayList<>();
        Step<?, ?> prev = noneStep.getPreviousStep();
        while (prev instanceof FilterStep) {
            removableFilters.add(prev);
            prev = prev.getPreviousStep();
        }
        if (prev instanceof GraphStep && ((GraphStep<?, ?>) prev).isStartStep()) {
            final InjectStep<?> emptyStart = new InjectStep<>(traversal);
            TraversalHelper.copyLabels(prev, emptyStart, false);
            for (final Step<?, ?> f : removableFilters) {
                TraversalHelper.copyLabels(f, noneStep, false);
                traversal.removeStep(f);
            }
            TraversalHelper.replaceStep((Step) prev, (Step) emptyStart, traversal);
        }
    }

    private boolean isConjunctiveRunUnsatisfiable(final List<Step> run) {
        // Pairwise same-target contradiction check (valid for arbitrary targets including Elements)
        for (int a = 0; a < run.size(); a++) {
            for (int b = a + 1; b < run.size(); b++) {
                if (areSameTargetStepsContradictory(run.get(a), run.get(b))) {
                    return true;
                }
            }
        }

        // Cross-target outer-endpoint envelope consistency (provably sound for all multi-interval lifetimes)
        final EnvelopeBounds env = new EnvelopeBounds();
        for (final Step<?, ?> s : run) {
            if (s instanceof AllenFilterStep) {
                final AllenFilterStep<?, ?> afs = (AllenFilterStep<?, ?>) s;
                final Lifetime tgt = extractConstantLifetime(afs.getReferenceTarget());
                if (tgt != null && !tgt.isEmpty()) {
                    if (!env.applyAllRelation(afs.getRelation(), tgt)) {
                        return true;
                    }
                }
            } else {
                final HasContainer hc = extractSingleAllConvexContainer(s);
                if (hc != null) {
                    final TemporalP tp = (TemporalP) hc.getPredicate();
                    final Lifetime tgt = extractConstantLifetime(tp.getValue());
                    if (tgt != null && tgt.getIntervalCount() == 1) {
                        if (!env.applyConvexPi22(tp.getGeneralizedIntervalRelation(), tgt.getStartMillis(0), tgt.getEndMillis(0))) {
                            return true;
                        }
                    }
                }
            }
        }

        // Cross-target Ligozat Theorem 4.2 composition check for \Pi(2, 2) convex predicates
        for (int a = 0; a < run.size(); a++) {
            final HasContainer hcA = extractSingleAllConvexContainer(run.get(a));
            if (hcA == null) continue;
            final TemporalP tpA = (TemporalP) hcA.getPredicate();
            final Lifetime ltA = extractConstantSingleProperInterval(tpA.getValue());
            if (ltA == null) continue;

            for (int b = a + 1; b < run.size(); b++) {
                final HasContainer hcB = extractSingleAllConvexContainer(run.get(b));
                if (hcB == null) continue;
                final TemporalP tpB = (TemporalP) hcB.getPredicate();
                final Lifetime ltB = extractConstantSingleProperInterval(tpB.getValue());
                if (ltB == null) continue;

                final GeneralizedRelation relAB = GeneralizedRelation.between(ltA, ltB);
                final GeneralizedIntervalRelation allowed = tpA.getGeneralizedIntervalRelation()
                        .transpose().compose(tpB.getGeneralizedIntervalRelation());
                if (!allowed.contains(relAB)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean areSameTargetStepsContradictory(final Step<?, ?> sA, final Step<?, ?> sB) {
        if (sA instanceof AllenFilterStep && sB instanceof AllenFilterStep) {
            final AllenFilterStep<?, ?> afA = (AllenFilterStep<?, ?>) sA;
            final AllenFilterStep<?, ?> afB = (AllenFilterStep<?, ?>) sB;
            if (!targetsEqual(afA.getReferenceTarget(), afB.getReferenceTarget())) {
                return false;
            }
            return areAllenAllRelationsDisjoint(afA.getRelation(), afB.getRelation());
        }
        final HasContainer hcA = extractSingleAllConvexContainer(sA);
        final HasContainer hcB = extractSingleAllConvexContainer(sB);
        if (hcA != null && hcB != null) {
            final TemporalP tpA = (TemporalP) hcA.getPredicate();
            final TemporalP tpB = (TemporalP) hcB.getPredicate();
            return targetsEqual(tpA.getValue(), tpB.getValue())
                    && tpA.getGeneralizedIntervalRelation().intersect(tpB.getGeneralizedIntervalRelation()).isEmpty();
        }
        if (sA instanceof AllenFilterStep && hcB != null) {
            return isAllenDisjointFromConvex((AllenFilterStep<?, ?>) sA, (TemporalP) hcB.getPredicate());
        }
        if (sB instanceof AllenFilterStep && hcA != null) {
            return isAllenDisjointFromConvex((AllenFilterStep<?, ?>) sB, (TemporalP) hcA.getPredicate());
        }
        return false;
    }

    private static boolean isAllenDisjointFromConvex(final AllenFilterStep<?, ?> afs, final TemporalP convexTp) {
        if (!targetsEqual(afs.getReferenceTarget(), convexTp.getValue())) {
            return false;
        }
        final List<GeneralizedRelation> atoms = temporalToPi22Atoms(afs.getRelation());
        if (atoms == null) {
            // disjoint: incompatible with any convex relation contained in intersects
            if (afs.getRelation() == Temporal.disjoint) {
                return GeneralizedIntervalRelation.ALLEN_INTERSECTS.containsInterval(convexTp.getGeneralizedIntervalRelation());
            }
            return false;
        }
        final GeneralizedIntervalRelation gir = convexTp.getGeneralizedIntervalRelation();
        for (final GeneralizedRelation atom : atoms) {
            if (gir.contains(atom)) {
                return false;
            }
        }
        return true;
    }

    private static boolean areAllenAllRelationsDisjoint(final Temporal r1, final Temporal r2) {
        if (r1 == r2) return false;
        final boolean r1Base = isBaseAllen13(r1);
        final boolean r2Base = isBaseAllen13(r2);
        if (r1Base && r2Base) {
            // The 13 base Allen relations are strictly mutually exclusive under holistic ALL semantics.
            return true;
        }
        if ((r1 == Temporal.intersects && isDisjointImplying(r2))
                || (r2 == Temporal.intersects && isDisjointImplying(r1))) {
            return true;
        }
        if ((r1 == Temporal.disjoint && isOverlapImplying(r2))
                || (r2 == Temporal.disjoint && isOverlapImplying(r1))) {
            return true;
        }
        return false;
    }

    private static boolean isBaseAllen13(final Temporal t) {
        return t != null && t != Temporal.intersects && t != Temporal.disjoint && t != Temporal.generalized;
    }

    private static boolean isDisjointImplying(final Temporal t) {
        return t == Temporal.disjoint || t == Temporal.precedes || t == Temporal.meets
                || t == Temporal.metBy || t == Temporal.succeeds;
    }

    private static boolean isOverlapImplying(final Temporal t) {
        return t == Temporal.intersects || t == Temporal.overlaps || t == Temporal.overlappedBy
                || t == Temporal.during || t == Temporal.contains || t == Temporal.starts
                || t == Temporal.startedBy || t == Temporal.finishes || t == Temporal.finishedBy
                || t == Temporal.eq;
    }

    private static boolean isTemporalAllFilterStep(final Step<?, ?> step) {
        if (step instanceof AllenFilterStep) {
            return ((AllenFilterStep<?, ?>) step).getQuantifier() == Temporal.Quantifier.ALL;
        }
        return extractSingleAllConvexContainer(step) != null;
    }

    private static HasContainer extractSingleAllConvexContainer(final Step<?, ?> step) {
        if (!(step instanceof HasStep)) {
            return null;
        }
        final HasStep<?> hs = (HasStep<?>) step;
        if (hs.getHasContainers().size() != 1) {
            return null;
        }
        final HasContainer hc = hs.getHasContainers().get(0);
        if (!Lifetime.TEMPORAL_INTERVALS.equals(hc.getKey()) || !(hc.getPredicate() instanceof TemporalP)) {
            return null;
        }
        final TemporalP tp = (TemporalP) hc.getPredicate();
        if (tp.isNegated() || tp.getQuantifier() != Temporal.Quantifier.ALL) {
            return null;
        }
        final GeneralizedIntervalRelation gir = tp.getGeneralizedIntervalRelation();
        return (gir != null && !gir.isEmpty() && gir.getP() == 2 && gir.getQ() == 2) ? hc : null;
    }

    private static List<GeneralizedRelation> temporalToPi22Atoms(final Temporal op) {
        if (op == null || op == Temporal.disjoint || op == Temporal.generalized) {
            return null;
        }
        if (op == Temporal.intersects) {
            return GeneralizedIntervalRelation.ALLEN_INTERSECTS.toRelations();
        }
        return Collections.singletonList(GeneralizedRelation.fromAllenTemporal(op));
    }

    private static boolean isProperTargetForPi22(final Object target) {
        if (target == null || target instanceof Element) {
            return false;
        }
        final Lifetime lt = extractConstantLifetime(target);
        if (lt == null || lt.isEmpty()) {
            return false;
        }
        final int n = lt.getIntervalCount();
        for (int i = 0; i < n; i++) {
            if (lt.getStartMillis(i) >= lt.getEndMillis(i)) {
                return false;
            }
        }
        return true;
    }

    private static Lifetime extractConstantLifetime(final Object target) {
        if (target == null || target instanceof Element) {
            return null;
        }
        try {
            return Temporal.extractLifetime(target);
        } catch (final RuntimeException ignored) {
            return null;
        }
    }

    private static Lifetime extractConstantSingleProperInterval(final Object target) {
        final Lifetime lt = extractConstantLifetime(target);
        if (lt == null || lt.getIntervalCount() != 1) {
            return null;
        }
        return lt.getStartMillis(0) < lt.getEndMillis(0) ? lt : null;
    }

    private static boolean targetsEqual(final Object a, final Object b) {
        if (Objects.equals(a, b)) {
            return true;
        }
        if (a instanceof Element || b instanceof Element) {
            return false;
        }
        final Lifetime la = extractConstantLifetime(a);
        final Lifetime lb = extractConstantLifetime(b);
        return la != null && la.equals(lb);
    }

    /**
     * Sound outer-endpoint envelope constraints on {@code (s_X, e_X)} (with {@code s_X <= e_X}) implied by
     * holistic {@code ALL} relations against constant targets.
     */
    private static final class EnvelopeBounds {
        long minS = Long.MIN_VALUE; boolean minSInc = true;
        long maxS = Long.MAX_VALUE; boolean maxSInc = true;
        long minE = Long.MIN_VALUE; boolean minEInc = true;
        long maxE = Long.MAX_VALUE; boolean maxEInc = true;

        boolean tightenMinS(final long v, final boolean inc) {
            if (v > minS || (v == minS && !inc)) { minS = v; minSInc = inc; }
            return isConsistent();
        }

        boolean tightenMaxS(final long v, final boolean inc) {
            if (v < maxS || (v == maxS && !inc)) { maxS = v; maxSInc = inc; }
            return isConsistent();
        }

        boolean tightenMinE(final long v, final boolean inc) {
            if (v > minE || (v == minE && !inc)) { minE = v; minEInc = inc; }
            return isConsistent();
        }

        boolean tightenMaxE(final long v, final boolean inc) {
            if (v < maxE || (v == maxE && !inc)) { maxE = v; maxEInc = inc; }
            return isConsistent();
        }

        boolean isConsistent() {
            if (minS > maxS || (minS == maxS && (!minSInc || !maxSInc))) return false;
            if (minE > maxE || (minE == maxE && (!minEInc || !maxEInc))) return false;
            // Every valid lifetime satisfies s_X <= e_X (strict < for proper intervals, == allowed for point intervals)
            return !(minS > maxE || (minS == maxE && (!minSInc || !maxEInc)));
        }

        boolean applyAllRelation(final Temporal rel, final Lifetime tgt) {
            final long sY = tgt.getStartMillis();
            final long eY = tgt.getEndMillis();
            switch (rel) {
                case precedes:     return tightenMaxE(sY, false);
                case meets:        return tightenMinE(sY, true) && tightenMaxE(sY, true);
                case succeeds:     return tightenMinS(eY, false);
                case metBy:        return tightenMinS(eY, true) && tightenMaxS(eY, true);
                case during:       return tightenMinS(sY, false) && tightenMaxE(eY, false);
                case starts:       return tightenMinS(sY, true) && tightenMaxS(sY, true) && tightenMaxE(eY, false);
                case finishes:     return tightenMinS(sY, false) && tightenMinE(eY, true) && tightenMaxE(eY, true);
                case contains:     return tightenMaxS(sY, false) && tightenMinE(eY, false);
                case startedBy:    return tightenMinS(sY, true) && tightenMaxS(sY, true) && tightenMinE(eY, false);
                case finishedBy:   return tightenMaxS(sY, false) && tightenMinE(eY, true) && tightenMaxE(eY, true);
                case overlaps:     return tightenMaxS(sY, false) && tightenMinE(sY, false) && tightenMaxE(eY, false);
                case overlappedBy: return tightenMinS(sY, false) && tightenMaxS(eY, false) && tightenMinE(eY, false);
                case eq:           return tightenMinS(sY, true) && tightenMaxS(sY, true) && tightenMinE(eY, true) && tightenMaxE(eY, true);
                case intersects:   return tightenMaxS(eY, true) && tightenMinE(sY, true);
                default:           return true;
            }
        }

        boolean applyConvexPi22(final GeneralizedIntervalRelation gir, final long sY, final long eY) {
            if (sY >= eY) return true;
            final int l1 = gir.getLower().getZone(1);
            final int u1 = gir.getUpper().getZone(1);
            final int l2 = gir.getLower().getZone(2);
            final int u2 = gir.getUpper().getZone(2);
            if (!applyZoneLower(l1, sY, eY, true) || !applyZoneUpper(u1, sY, eY, true)) return false;
            return applyZoneLower(l2, sY, eY, false) && applyZoneUpper(u2, sY, eY, false);
        }

        private boolean applyZoneLower(final int z, final long sY, final long eY, final boolean isStart) {
            switch (z) {
                case 1: return isStart ? tightenMinS(sY, true) : tightenMinE(sY, true);
                case 2: return isStart ? tightenMinS(sY, false) : tightenMinE(sY, false);
                case 3: return isStart ? tightenMinS(eY, true) : tightenMinE(eY, true);
                case 4: return isStart ? tightenMinS(eY, false) : tightenMinE(eY, false);
                default: return true;
            }
        }

        private boolean applyZoneUpper(final int z, final long sY, final long eY, final boolean isStart) {
            switch (z) {
                case 0: return isStart ? tightenMaxS(sY, false) : tightenMaxE(sY, false);
                case 1: return isStart ? tightenMaxS(sY, true) : tightenMaxE(sY, true);
                case 2: return isStart ? tightenMaxS(eY, false) : tightenMaxE(eY, false);
                case 3: return isStart ? tightenMaxS(eY, true) : tightenMaxE(eY, true);
                default: return true;
            }
        }
    }

    public static TemporalAlgebraicOptimizationStrategy instance() {
        return INSTANCE;
    }

    private Object readResolve() {
        return INSTANCE;
    }
}
