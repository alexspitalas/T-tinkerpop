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

import org.antlr.v4.runtime.tree.ParseTree;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Temporal;
import org.apache.tinkerpop.gremlin.process.traversal.TemporalP;
import org.apache.tinkerpop.gremlin.process.traversal.TextP;
import org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedIntervalRelation;
import org.apache.tinkerpop.gremlin.structure.temporal.GeneralizedRelation;

import java.util.Collection;
import java.util.List;
import java.util.Set;

public class TraversalPredicateVisitor extends DefaultGremlinBaseVisitor<P> {

    protected final GremlinAntlrToJava antlr;

    public TraversalPredicateVisitor(final GremlinAntlrToJava antlr) {
        this.antlr = antlr;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public P visitTraversalPredicate(final GremlinParser.TraversalPredicateContext ctx) {
        switch(ctx.getChildCount()) {
            case 1:
                // handle simple predicate
                return visitChildren(ctx);
            case 5: {
                final String modifier = ctx.getChild(2).getText();
                final P predicate = visit(ctx.getChild(0));
                switch (modifier) {
                    case "negate":
                        return predicate.negate();
                    case "any":
                        if (!(predicate instanceof TemporalP)) {
                            throw new GremlinParserException("any() modifier is only supported on TemporalP predicates");
                        }
                        return ((TemporalP) predicate).any();
                    case "all":
                        if (!(predicate instanceof TemporalP)) {
                            throw new GremlinParserException("all() modifier is only supported on TemporalP predicates");
                        }
                        return ((TemporalP) predicate).all();
                    case "transpose":
                        if (!(predicate instanceof TemporalP)) {
                            throw new GremlinParserException("transpose() modifier is only supported on TemporalP predicates");
                        }
                        return ((TemporalP) predicate).transpose();
                    default:
                        throw new GremlinParserException("Unrecognized predicate modifier: " + modifier);
                }
            }
            case 6:
                final int childIndexOfParameterOperator = 2;
                final int childIndexOfCaller = 0;
                final int childIndexOfArgument = 4;

                if (ctx.getChild(childIndexOfParameterOperator).getText().equals("or")) {
                    // handle or
                    return visit(ctx.getChild(childIndexOfCaller)).or(visit(ctx.getChild(childIndexOfArgument)));
                } else {
                    // handle and
                    return visit(ctx.getChild(childIndexOfCaller)).and(visit(ctx.getChild(childIndexOfArgument)));
                }
            default:
                throw new RuntimeException("unexpected number of children in TraversalPredicateContext " + ctx.getChildCount());
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public P visitTraversalPredicate_eq(final GremlinParser.TraversalPredicate_eqContext ctx) {
        return P.eq(getSingleGenericLiteralArgument(ctx));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public P visitTraversalPredicate_neq(final GremlinParser.TraversalPredicate_neqContext ctx) {
        return P.neq(getSingleGenericLiteralArgument(ctx));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public P visitTraversalPredicate_lt(final GremlinParser.TraversalPredicate_ltContext ctx) {
        return P.lt(getSingleGenericLiteralArgument(ctx));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public P visitTraversalPredicate_lte(final GremlinParser.TraversalPredicate_lteContext ctx) {
        return P.lte(getSingleGenericLiteralArgument(ctx));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public P visitTraversalPredicate_gt(final GremlinParser.TraversalPredicate_gtContext ctx) {
        return P.gt(getSingleGenericLiteralArgument(ctx));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public P visitTraversalPredicate_gte(final GremlinParser.TraversalPredicate_gteContext ctx) {
        return P.gte(getSingleGenericLiteralArgument(ctx));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public P visitTraversalPredicate_inside(final GremlinParser.TraversalPredicate_insideContext ctx) {
        final Object[] arguments = getDoubleGenericLiteralArgument(ctx);
        return P.inside(arguments[0], arguments[1]);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public P visitTraversalPredicate_outside(final GremlinParser.TraversalPredicate_outsideContext ctx) {
        final Object[] arguments = getDoubleGenericLiteralArgument(ctx);
        return P.outside(arguments[0], arguments[1]);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public P visitTraversalPredicate_between(final GremlinParser.TraversalPredicate_betweenContext ctx) {
        final Object[] arguments = getDoubleGenericLiteralArgument(ctx);
        return P.between(arguments[0], arguments[1]);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public P visitTraversalPredicate_within(final GremlinParser.TraversalPredicate_withinContext ctx) {
        // called with no args which is valid for java/groovy
        if (ctx.getChildCount() == 3) return P.within();

        final Object arguments = antlr.argumentVisitor.visitGenericLiteralListArgument(ctx.genericLiteralListArgument());

        if (arguments instanceof Object[]) {
            // when generic literal list is consist of a comma separated generic literals
            return P.within((Object []) arguments);
        } else if (arguments instanceof List || arguments instanceof Set) {
            // when generic literal list is consist of a collection of generic literals, E.g. range
            return P.within((Collection) arguments);
        } else {
            // when generic literal list is consist of a single generic literal
            return P.within(arguments);
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public P visitTraversalPredicate_without(final GremlinParser.TraversalPredicate_withoutContext ctx) {
        // called with no args which is valid for java/groovy
        if (ctx.getChildCount() == 3) return P.without();

        final Object arguments = antlr.argumentVisitor.visitGenericLiteralListArgument(ctx.genericLiteralListArgument());

        if (arguments instanceof Object[]) {
            // when generic literal list is consist of a comma separated generic literals
            return P.without((Object [])arguments);
        } else if (arguments instanceof List) {
            // when generic literal list is consist of a collection of generic literals, E.g. range
            return P.without((List)arguments);
        } else {
            // when generic literal list is consist of a single generic literal
            return P.without(arguments);
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public P visitTraversalPredicate_not(final GremlinParser.TraversalPredicate_notContext ctx) {
        return P.not(visitTraversalPredicate(ctx.traversalPredicate()));
    }

    @Override
    public P visitTraversalPredicate_containing(final GremlinParser.TraversalPredicate_containingContext ctx) {
        return TextP.containing((String) antlr.argumentVisitor.visitStringArgument(ctx.stringArgument()));
    }

    @Override
    public P visitTraversalPredicate_notContaining(final GremlinParser.TraversalPredicate_notContainingContext ctx) {
        return TextP.notContaining((String) antlr.argumentVisitor.visitStringArgument(ctx.stringArgument()));
    }

    @Override
    public P visitTraversalPredicate_notEndingWith(final GremlinParser.TraversalPredicate_notEndingWithContext ctx) {
        return TextP.notEndingWith((String) antlr.argumentVisitor.visitStringArgument(ctx.stringArgument()));
    }

    @Override
    public P visitTraversalPredicate_endingWith(final GremlinParser.TraversalPredicate_endingWithContext ctx) {
        return TextP.endingWith((String) antlr.argumentVisitor.visitStringArgument(ctx.stringArgument()));
    }

    @Override
    public P visitTraversalPredicate_startingWith(final GremlinParser.TraversalPredicate_startingWithContext ctx) {
        return TextP.startingWith((String) antlr.argumentVisitor.visitStringArgument(ctx.stringArgument()));
    }

    @Override
    public P visitTraversalPredicate_notStartingWith(final GremlinParser.TraversalPredicate_notStartingWithContext ctx) {
        return TextP.notStartingWith((String) antlr.argumentVisitor.visitStringArgument(ctx.stringArgument()));
    }

    @Override
    public P visitTraversalPredicate_regex(final GremlinParser.TraversalPredicate_regexContext ctx) {
        return TextP.regex((String) antlr.argumentVisitor.visitStringArgument(ctx.stringArgument()));
    }

    @Override
    public P visitTraversalPredicate_notRegex(final GremlinParser.TraversalPredicate_notRegexContext ctx) {
        return TextP.notRegex((String) antlr.argumentVisitor.visitStringArgument(ctx.stringArgument()));
    }

    @Override
    public P visitTraversalPredicate_temporalIntersects(final GremlinParser.TraversalPredicate_temporalIntersectsContext ctx) {
        return TemporalP.intersects(getSingleGenericLiteralArgument(ctx));
    }

    @Override
    public P visitTraversalPredicate_temporalDisjoint(final GremlinParser.TraversalPredicate_temporalDisjointContext ctx) {
        return TemporalP.disjoint(getSingleGenericLiteralArgument(ctx));
    }

    @Override
    public P visitTraversalPredicate_temporalOverlaps(final GremlinParser.TraversalPredicate_temporalOverlapsContext ctx) {
        return TemporalP.overlaps(getSingleGenericLiteralArgument(ctx));
    }

    @Override
    public P visitTraversalPredicate_temporalPrecedes(final GremlinParser.TraversalPredicate_temporalPrecedesContext ctx) {
        return TemporalP.precedes(getSingleGenericLiteralArgument(ctx));
    }

    @Override
    public P visitTraversalPredicate_temporalSucceeds(final GremlinParser.TraversalPredicate_temporalSucceedsContext ctx) {
        return TemporalP.succeeds(getSingleGenericLiteralArgument(ctx));
    }

    @Override
    public P visitTraversalPredicate_temporalOverlappedBy(final GremlinParser.TraversalPredicate_temporalOverlappedByContext ctx) {
        return TemporalP.overlappedBy(getSingleGenericLiteralArgument(ctx));
    }

    @Override
    public P visitTraversalPredicate_temporalMeets(final GremlinParser.TraversalPredicate_temporalMeetsContext ctx) {
        return TemporalP.meets(getSingleGenericLiteralArgument(ctx));
    }

    @Override
    public P visitTraversalPredicate_temporalMetBy(final GremlinParser.TraversalPredicate_temporalMetByContext ctx) {
        return TemporalP.metBy(getSingleGenericLiteralArgument(ctx));
    }

    @Override
    public P visitTraversalPredicate_temporalDuring(final GremlinParser.TraversalPredicate_temporalDuringContext ctx) {
        return TemporalP.during(getSingleGenericLiteralArgument(ctx));
    }

    @Override
    public P visitTraversalPredicate_temporalContains(final GremlinParser.TraversalPredicate_temporalContainsContext ctx) {
        return TemporalP.contains(getSingleGenericLiteralArgument(ctx));
    }

    @Override
    public P visitTraversalPredicate_temporalEq(final GremlinParser.TraversalPredicate_temporalEqContext ctx) {
        return TemporalP.eq(getSingleGenericLiteralArgument(ctx));
    }

    @Override
    public P visitTraversalPredicate_temporalStarts(final GremlinParser.TraversalPredicate_temporalStartsContext ctx) {
        return TemporalP.starts(getSingleGenericLiteralArgument(ctx));
    }

    @Override
    public P visitTraversalPredicate_temporalStartedBy(final GremlinParser.TraversalPredicate_temporalStartedByContext ctx) {
        return TemporalP.startedBy(getSingleGenericLiteralArgument(ctx));
    }

    @Override
    public P visitTraversalPredicate_temporalFinishes(final GremlinParser.TraversalPredicate_temporalFinishesContext ctx) {
        return TemporalP.finishes(getSingleGenericLiteralArgument(ctx));
    }

    @Override
    public P visitTraversalPredicate_temporalFinishedBy(final GremlinParser.TraversalPredicate_temporalFinishedByContext ctx) {
        return TemporalP.finishedBy(getSingleGenericLiteralArgument(ctx));
    }

    @Override
    public P visitTraversalPredicate_temporalBetween(final GremlinParser.TraversalPredicate_temporalBetweenContext ctx) {
        final Temporal lower = antlr.argumentVisitor.parseTemporal(ctx.traversalTemporalArgument(0));
        final Temporal upper = antlr.argumentVisitor.parseTemporal(ctx.traversalTemporalArgument(1));
        final Object value = antlr.argumentVisitor.visitGenericLiteralArgument(ctx.genericLiteralArgument());
        return TemporalP.between(lower, upper, value);
    }

    @Override
    public P visitTraversalPredicate_temporalGeneralized(final GremlinParser.TraversalPredicate_temporalGeneralizedContext ctx) {
        final Object target = antlr.argumentVisitor.visitGenericLiteralArgument(ctx.genericLiteralArgument(0));
        if (ctx.genericLiteralArgument().size() == 1) {
            return TemporalP.generalized(target);
        }
        final Object spec = antlr.argumentVisitor.visitGenericLiteralArgument(ctx.genericLiteralArgument(1));
        if (spec instanceof GeneralizedRelation) {
            return TemporalP.generalized(target, (GeneralizedRelation) spec);
        } else if (spec instanceof GeneralizedIntervalRelation) {
            return TemporalP.generalized(target, (GeneralizedIntervalRelation) spec);
        }
        throw new GremlinParserException("TemporalP.generalized() 2nd argument must be GeneralizedRelation or GeneralizedIntervalRelation");
    }

    @Override
    public P visitTraversalPredicate_temporalAnyGeneralized(final GremlinParser.TraversalPredicate_temporalAnyGeneralizedContext ctx) {
        final Object target = antlr.argumentVisitor.visitGenericLiteralArgument(ctx.genericLiteralArgument(0));
        if (ctx.genericLiteralArgument().size() == 1) {
            return TemporalP.anyGeneralized(target);
        }
        final Object spec = antlr.argumentVisitor.visitGenericLiteralArgument(ctx.genericLiteralArgument(1));
        if (spec instanceof GeneralizedRelation) {
            return TemporalP.anyGeneralized(target, (GeneralizedRelation) spec);
        } else if (spec instanceof GeneralizedIntervalRelation) {
            return TemporalP.anyGeneralized(target, (GeneralizedIntervalRelation) spec);
        }
        throw new GremlinParserException("TemporalP.anyGeneralized() 2nd argument must be GeneralizedRelation or GeneralizedIntervalRelation");
    }

    @Override
    public P visitTraversalPredicate_temporalNotGeneralized(final GremlinParser.TraversalPredicate_temporalNotGeneralizedContext ctx) {
        final Object target = antlr.argumentVisitor.visitGenericLiteralArgument(ctx.genericLiteralArgument(0));
        if (ctx.genericLiteralArgument().size() == 1) {
            return TemporalP.notGeneralized(target);
        }
        final Object spec = antlr.argumentVisitor.visitGenericLiteralArgument(ctx.genericLiteralArgument(1));
        if (spec instanceof GeneralizedRelation) {
            return TemporalP.notGeneralized(target, (GeneralizedRelation) spec);
        } else if (spec instanceof GeneralizedIntervalRelation) {
            return TemporalP.notGeneralized(target, (GeneralizedIntervalRelation) spec);
        }
        throw new GremlinParserException("TemporalP.notGeneralized() 2nd argument must be GeneralizedRelation or GeneralizedIntervalRelation");
    }

    @Override
    public P visitTraversalPredicate_temporalNotAnyGeneralized(final GremlinParser.TraversalPredicate_temporalNotAnyGeneralizedContext ctx) {
        final Object target = antlr.argumentVisitor.visitGenericLiteralArgument(ctx.genericLiteralArgument(0));
        if (ctx.genericLiteralArgument().size() == 1) {
            return TemporalP.notAnyGeneralized(target);
        }
        final Object spec = antlr.argumentVisitor.visitGenericLiteralArgument(ctx.genericLiteralArgument(1));
        if (spec instanceof GeneralizedRelation) {
            return TemporalP.notAnyGeneralized(target, (GeneralizedRelation) spec);
        } else if (spec instanceof GeneralizedIntervalRelation) {
            return TemporalP.notAnyGeneralized(target, (GeneralizedIntervalRelation) spec);
        }
        throw new GremlinParserException("TemporalP.notAnyGeneralized() 2nd argument must be GeneralizedRelation or GeneralizedIntervalRelation");
    }

    @Override
    public P visitTraversalPredicate_temporalAny(final GremlinParser.TraversalPredicate_temporalAnyContext ctx) {
        return TemporalP.any(
                antlr.argumentVisitor.parseTemporal(ctx.traversalTemporalArgument()),
                antlr.argumentVisitor.visitGenericLiteralArgument(ctx.genericLiteralArgument()));
    }

    @Override
    public P visitTraversalPredicate_temporalAll(final GremlinParser.TraversalPredicate_temporalAllContext ctx) {
        return TemporalP.all(
                antlr.argumentVisitor.parseTemporal(ctx.traversalTemporalArgument()),
                antlr.argumentVisitor.visitGenericLiteralArgument(ctx.genericLiteralArgument()));
    }

    @Override
    public P visitTraversalPredicate_temporalNot(final GremlinParser.TraversalPredicate_temporalNotContext ctx) {
        return TemporalP.not(
                antlr.argumentVisitor.parseTemporal(ctx.traversalTemporalArgument()),
                antlr.argumentVisitor.visitGenericLiteralArgument(ctx.genericLiteralArgument()));
    }

    @Override
    public P visitTraversalPredicate_temporalNotAny(final GremlinParser.TraversalPredicate_temporalNotAnyContext ctx) {
        return TemporalP.notAny(
                antlr.argumentVisitor.parseTemporal(ctx.traversalTemporalArgument()),
                antlr.argumentVisitor.visitGenericLiteralArgument(ctx.genericLiteralArgument()));
    }

    /**
     * Get 2 generic literal arguments from the antlr parse tree context, where the arguments have the child index
     * of 2 and 4
     */
    private Object[] getDoubleGenericLiteralArgument(final ParseTree ctx) {
        final int childIndexOfParameterFirst = 2;
        final int childIndexOfParameterSecond = 4;

        final Object first = antlr.argumentVisitor.visitGenericLiteralArgument(
                ParseTreeContextCastHelper.castChildToGenericLiteral(ctx, childIndexOfParameterFirst));
        final Object second = antlr.argumentVisitor.visitGenericLiteralArgument(
                ParseTreeContextCastHelper.castChildToGenericLiteral(ctx, childIndexOfParameterSecond));

        return new Object[]{first, second};
    }

    /**
     * Get 1 generic literal argument from the antlr parse tree context, where the arguments have the child index
     * of 2
     */
    private Object getSingleGenericLiteralArgument(final ParseTree ctx) {
        final int childIndexOfParameterValue = 2;

        return antlr.argumentVisitor.visitGenericLiteralArgument(
                ParseTreeContextCastHelper.castChildToGenericLiteral(ctx, childIndexOfParameterValue));
    }
}
