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
package org.apache.tinkerpop.gremlin.process.traversal.step.filter;

import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.CountGlobalStep;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.VertexProperty;
import org.apache.tinkerpop.gremlin.structure.temporal.TemporalEdge;
import org.apache.tinkerpop.gremlin.structure.temporal.TemporalElement;
import org.apache.tinkerpop.gremlin.structure.temporal.TemporalVertex;
import org.apache.tinkerpop.gremlin.structure.temporal.TemporalVertexProperty;
import org.apache.tinkerpop.gremlin.structure.util.StringFactory;
import org.apache.tinkerpop.gremlin.util.LifetimeHelper;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;

import java.util.Date;
import java.util.Objects;

/**
 * A filter step that restricts the traversal to elements alive at a given point in time.
 *
 * <p>For each {@link Element} in the traverser, this step:
 * <ol>
 *   <li>Drops it if {@code !isAliveAt(element, instant)}.</li>
 *   <li>Wraps passing {@link Vertex}, {@link Edge}, and {@link VertexProperty} elements
 *       in {@link TemporalVertex}, {@link TemporalEdge}, and {@link TemporalVertexProperty}
 *       respectively. These decorators propagate the temporal scope through all subsequent
 *       graph navigation without any strategy step-rewriting.</li>
 * </ol>
 * </p>
 *
 * <p>Non-element values (Strings, Numbers, Maps, etc.) pass through unchanged.</p>
 */
public final class AtTimeStep<S> extends FilterStep<S> {

    private final Date instant;
    private final Lifetime pointWindow;
    private transient boolean preFilteredByGraphStep = false;

    public AtTimeStep(final Traversal.Admin traversal, final Object instant) {
        super(traversal);
        if (null == instant)
            throw new IllegalArgumentException("Temporal instant cannot be null");
        this.instant = Lifetime.toTemporalDate(instant);
        this.pointWindow = Lifetime.from(this.instant, this.instant);
    }

    public Lifetime getPointWindow() {
        return pointWindow;
    }

    public void setPreFilteredByGraphStep(final boolean preFilteredByGraphStep) {
        this.preFilteredByGraphStep = preFilteredByGraphStep;
    }

    @Override
    @SuppressWarnings("unchecked")
    protected boolean filter(final Traverser.Admin<S> traverser) {
        final S current = traverser.get();

        // Non-element values pass through unchanged.
        if (!(current instanceof Element))
            return true;
        final Element element = (Element) current;
        final Element unwrappedTemporal = Lifetime.unwrapTemporalElement(element);
        final Element baseElement = Lifetime.unwrapElement(unwrappedTemporal);
        final Lifetime newContext;
        if (element != unwrappedTemporal && element instanceof TemporalElement) {
            final java.util.Optional<Lifetime> intersectOpt = LifetimeHelper.intersection(
                    ((TemporalElement) element).getLifetime(), pointWindow);
            if (!intersectOpt.isPresent())
                return false;
            newContext = intersectOpt.get();
        } else {
            newContext = pointWindow;
        }
        if (!(this.preFilteredByGraphStep && element == unwrappedTemporal)
                && !LifetimeHelper.isAliveDuring(baseElement, newContext))
            return false;

        // Avoid allocating decorator wrappers when feeding directly into a terminal CountGlobalStep.
        if (!(this.getNextStep() instanceof CountGlobalStep)) {
            if (unwrappedTemporal instanceof VertexProperty) {
                traverser.set((S) new TemporalVertexProperty<>((VertexProperty<?>) unwrappedTemporal, newContext));
            } else if (unwrappedTemporal instanceof Vertex) {
                traverser.set((S) new TemporalVertex((Vertex) unwrappedTemporal, newContext));
            } else if (unwrappedTemporal instanceof Edge) {
                traverser.set((S) new TemporalEdge((Edge) unwrappedTemporal, newContext));
            }
        }

        return true;
    }

    public Date getInstant() { return instant; }

    @Override
    public String toString() { return StringFactory.stepString(this, instant); }

    @Override
    public int hashCode() { return Objects.hash(super.hashCode(), instant); }

    @Override
    public boolean equals(final Object o) {
        if (this == o) return true;
        if (!(o instanceof AtTimeStep)) return false;
        return super.equals(o) && instant.equals(((AtTimeStep<?>) o).instant);
    }

    /**
     * {@code instant} is {@code final} and treated as effectively immutable within this class
     * (we never call {@link Date#setTime}), so the default bitwise clone from
     * {@link org.apache.tinkerpop.gremlin.process.traversal.step.util.AbstractStep#clone()}
     * is safe.
     */
    @Override
    @SuppressWarnings("CloneDoesntDeclareCloneNotSupportedException")
    public AtTimeStep<S> clone() {
        final AtTimeStep<S> clone = (AtTimeStep<S>) super.clone();
        clone.preFilteredByGraphStep = false;
        return clone;
    }
}
