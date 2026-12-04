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

package org.apache.tinkerpop.gremlin.process.traversal.step.map;

import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.AbstractStep;
import org.apache.tinkerpop.gremlin.process.traversal.traverser.TraverserRequirement;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalUtil;

import org.apache.tinkerpop.gremlin.structure.Direction;
import org.apache.tinkerpop.gremlin.structure.Graph;
import org.apache.tinkerpop.gremlin.structure.Property;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.VertexProperty;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;
import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime.DropMode;
import org.apache.tinkerpop.gremlin.structure.util.CloseableIterator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;

public class LifetimeStep<S> extends AbstractStep<S, S> implements  TraversalParent {
    public enum LifetimeMode {
        REPLACE,
        ADD,
        DROP
    }

    private LifetimeMode mode = LifetimeMode.REPLACE;
    private final DropMode dropMode;
    private Lifetime lifetime;
    private Traversal.Admin<S, ?> lifetimeTraversal;
    private Object startTime;
    private Object endTime;
    private Traversal.Admin<S, ?> startTimeTraversal;
    private Traversal.Admin<S, ?> endTimeTraversal;
    private boolean useTemporalParameters;
    private final String propertyKey;
    private final Object propertyValue;

    @SuppressWarnings("unchecked")
    public LifetimeStep(final Traversal.Admin traversal, final Object lifetime,
            final String propertyKey, final Object propertyValue) {
        super(traversal);
        this.mode = LifetimeMode.REPLACE;
        this.dropMode = DropMode.SOFT;

        if (lifetime instanceof Lifetime) {
            this.lifetime = (Lifetime) lifetime;
        } else if (lifetime instanceof Traversal) {
            this.lifetimeTraversal = this.integrateChild(((Traversal<S, ?>) lifetime).asAdmin());
        } else {
            throw new IllegalArgumentException("Unsupported lifetime parameter type: " +
                    (lifetime == null ? "null" : lifetime.getClass().getName()));
        }

        this.propertyKey = propertyKey;
        this.propertyValue = propertyValue;
        if (this.mode == LifetimeMode.DROP && this.propertyValue != null) {
            throw new IllegalArgumentException("Cannot specify a property value when dropping a lifetime interval");
        }
    }

    @SuppressWarnings("unchecked")
    public LifetimeStep(final Traversal.Admin traversal, final Object startTime, final Object endTime,
            final String propertyKey, final Object propertyValue, final LifetimeMode mode, final DropMode dropMode) {
        super(traversal);
        this.mode = mode != null ? mode : LifetimeMode.REPLACE;
        this.dropMode = Objects.requireNonNull(dropMode, "dropMode cannot be null");

        if (startTime instanceof Lifetime && null == endTime) {
            this.lifetime = (Lifetime) startTime;
            this.useTemporalParameters = false;
        } else {
            this.useTemporalParameters = true;

            if (startTime instanceof Traversal) {
                this.startTimeTraversal = this.integrateChild(((Traversal<S, ?>) startTime).asAdmin());
            } else {
                this.startTime = startTime;
            }

            if (endTime instanceof Traversal) {
                this.endTimeTraversal = this.integrateChild(((Traversal<S, ?>) endTime).asAdmin());
            } else {
                this.endTime = endTime;
            }
        }

        this.propertyKey = propertyKey;
        this.propertyValue = propertyValue;
        if (this.mode == LifetimeMode.DROP && this.propertyValue != null) {
            throw new IllegalArgumentException("Cannot specify a property value when dropping a lifetime interval");
        }
    }

    public LifetimeStep(final Traversal.Admin traversal, final Object startTime, final Object endTime,
            final String propertyKey, final Object propertyValue, final LifetimeMode mode) {
        this(traversal, startTime, endTime, propertyKey, propertyValue, mode, DropMode.SOFT);
    }

    public LifetimeStep(final Traversal.Admin traversal, final Object startTime, final Object endTime,
            final String propertyKey, final Object propertyValue) {
        this(traversal, startTime, endTime, propertyKey, propertyValue, LifetimeMode.REPLACE);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), this.lifetime, this.lifetimeTraversal, this.useTemporalParameters,
                this.startTime, this.endTime, this.mode, this.dropMode,
                this.startTimeTraversal, this.endTimeTraversal, this.propertyKey, this.propertyValue);
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj)
            return true;
        if (!(obj instanceof LifetimeStep))
            return false;
        if (!super.equals(obj))
            return false;

        LifetimeStep<?> that = (LifetimeStep<?>) obj;

        if (!Objects.equals(lifetime, that.lifetime))
            return false;
        if (!Objects.equals(lifetimeTraversal, that.lifetimeTraversal))
            return false;
        if (useTemporalParameters != that.useTemporalParameters)
            return false;
        if (mode != that.mode || dropMode != that.dropMode)
            return false;
        if (!Objects.equals(startTime, that.startTime))
            return false;
        if (!Objects.equals(endTime, that.endTime))
            return false;
        if (!Objects.equals(startTimeTraversal, that.startTimeTraversal))
            return false;
        if (!Objects.equals(endTimeTraversal, that.endTimeTraversal))
            return false;
        if (propertyKey != null ? !propertyKey.equals(that.propertyKey) : that.propertyKey != null)
            return false;
        return propertyValue != null ? propertyValue.equals(that.propertyValue) : that.propertyValue == null;
    }

    @Override
    protected Traverser.Admin<S> processNextStart() throws NoSuchElementException {
        final Traverser.Admin<S> traverser = this.starts.next();
        if (!(traverser.get() instanceof Element)) {
            throw new IllegalArgumentException("lifetime() can only be applied to graph elements, got: " +
                    (traverser.get() == null ? "null" : traverser.get().getClass().getName()));
        }

        // Evaluate traversal parameters at runtime
        final Lifetime actualLifetime = resolveLifetime(traverser);
        if (actualLifetime.isEmpty()) {
            if (mode == LifetimeMode.DROP) {
                return traverser;
            }
            throw new IllegalArgumentException("Cannot " + operationVerb() + " an empty lifetime");
        }
        final Element element = Lifetime.unwrapElement((Element) traverser.get());
        applyLifetimeMutation(element, actualLifetime);
        return traverser;
    }

    private void applyLifetimeMutation(final Element element, final Lifetime actualLifetime) {
        Lifetime finalLifetime = actualLifetime;
        if (this.propertyKey == null && (mode == LifetimeMode.DROP || (mode == LifetimeMode.ADD && Lifetime.hasLifetimeProperties(element)))) {
            final int count = actualLifetime.getIntervalCount();
            if (mode == LifetimeMode.ADD) {
                Lifetime currentLifetime = Lifetime.fromProperties(element);
                for (int i = 0; i < count; i++) {
                    currentLifetime = currentLifetime.addInterval(actualLifetime.getStartMillis(i), actualLifetime.getEndMillis(i));
                }
                finalLifetime = currentLifetime;
            } else if (mode == LifetimeMode.DROP) {
                final Lifetime initialLifetime = resolveCurrentLifetimeForDrop(element);
                Lifetime currentLifetime = initialLifetime;
                for (int i = 0; i < count; i++) {
                    currentLifetime = currentLifetime.dropInterval(actualLifetime.getStartMillis(i), actualLifetime.getEndMillis(i));
                }
                if (!Lifetime.hasLifetimeProperties(element) && currentLifetime.equals(initialLifetime)) {
                    return;
                }
                finalLifetime = currentLifetime;
            }
        }

        if (this.propertyKey == null && mode == LifetimeMode.DROP && finalLifetime.isEmpty()) {
            if (dropMode == DropMode.HARD)
                element.remove();
            else if (dropMode == DropMode.SOFT)
                throw new IllegalArgumentException("Cannot soft drop an interval that leaves the lifetime empty");
            return;
        }

        if (element instanceof Vertex) {
            final Vertex vertex = (Vertex) element;

            if (this.propertyKey != null && this.propertyValue != null) {
                if (mode == LifetimeMode.DROP) {
                    throw new IllegalArgumentException("Cannot specify a property value when dropping a lifetime interval");
                }
                if (mode == LifetimeMode.ADD) {
                    final List<VertexProperty<Object>> matchingProps = new ArrayList<>();
                    final Iterator<VertexProperty<Object>> propIter = vertex.properties(this.propertyKey);
                    try {
                        while (propIter.hasNext()) {
                            final VertexProperty<Object> vp = propIter.next();
                            if (Objects.equals(vp.value(), this.propertyValue)) {
                                matchingProps.add(vp);
                            }
                        }
                    } finally {
                        CloseableIterator.closeIterator(propIter);
                    }
                    if (!matchingProps.isEmpty()) {
                        final Map<VertexProperty<Object>, Lifetime> updates = new LinkedHashMap<>();
                        for (final VertexProperty<Object> vp : matchingProps) {
                            Lifetime updated = Lifetime.hasLifetimeProperties(vp)
                                    ? Lifetime.fromProperties(vp)
                                    : actualLifetime;
                            if (Lifetime.hasLifetimeProperties(vp)) {
                                final int count = actualLifetime.getIntervalCount();
                                for (int i = 0; i < count; i++) {
                                    updated = updated.addInterval(actualLifetime.getStartMillis(i), actualLifetime.getEndMillis(i));
                                }
                            }
                            validateVertexPropertyLifetime(vertex, updated);
                            updates.put(vp, updated);
                        }
                        for (final Map.Entry<VertexProperty<Object>, Lifetime> entry : updates.entrySet()) {
                            entry.getValue().attachTo(entry.getKey());
                        }
                        return;
                    }
                }
                validateVertexPropertyLifetime(vertex, finalLifetime);
                final List<VertexProperty<Object>> untimedProps = new ArrayList<>();
                final Iterator<VertexProperty<Object>> propIter = vertex.properties(this.propertyKey);
                try {
                    while (propIter.hasNext()) {
                        final VertexProperty<Object> vp = propIter.next();
                        if (!Lifetime.hasLifetimeProperties(vp)) {
                            untimedProps.add(vp);
                        }
                    }
                } finally {
                    CloseableIterator.closeIterator(propIter);
                }
                untimedProps.forEach(VertexProperty::remove);
                vertex.property(VertexProperty.Cardinality.list, this.propertyKey, this.propertyValue,
                        finalLifetime.toProperties());
            } else if (this.propertyKey != null) {
                final List<VertexProperty<Object>> existingProps = new ArrayList<>();
                final Iterator<VertexProperty<Object>> propIter = vertex.properties(this.propertyKey);
                try {
                    while (propIter.hasNext()) {
                        existingProps.add(propIter.next());
                    }
                } finally {
                    CloseableIterator.closeIterator(propIter);
                }
                if (existingProps.isEmpty()) {
                    throw new IllegalStateException("The property does not exist as the key has no associated value for the provided element: " + vertex + ":" + this.propertyKey);
                }
                final Map<VertexProperty<Object>, Lifetime> propsToUpdate = new LinkedHashMap<>();
                final List<VertexProperty<Object>> propsToRemove = new ArrayList<>();
                final int count = actualLifetime.getIntervalCount();
                for (final VertexProperty<Object> vp : existingProps) {
                    if (mode == LifetimeMode.REPLACE) {
                        validateVertexPropertyLifetime(vertex, actualLifetime);
                        propsToUpdate.put(vp, actualLifetime);
                    } else if (mode == LifetimeMode.ADD) {
                        Lifetime updated;
                        if (Lifetime.hasLifetimeProperties(vp)) {
                            updated = Lifetime.fromProperties(vp);
                            for (int i = 0; i < count; i++) {
                                updated = updated.addInterval(actualLifetime.getStartMillis(i), actualLifetime.getEndMillis(i));
                            }
                        } else {
                            updated = actualLifetime;
                        }
                        validateVertexPropertyLifetime(vertex, updated);
                        propsToUpdate.put(vp, updated);
                    } else if (mode == LifetimeMode.DROP) {
                        final boolean hadExplicit = Lifetime.hasLifetimeProperties(vp);
                        final Lifetime initialVpLt = hadExplicit ? Lifetime.fromProperties(vp) : resolveCurrentLifetimeForDrop(vp);
                        Lifetime updated = initialVpLt;
                        for (int i = 0; i < count; i++) {
                            updated = updated.dropInterval(actualLifetime.getStartMillis(i), actualLifetime.getEndMillis(i));
                        }
                        if (!hadExplicit && updated.equals(initialVpLt)) {
                            continue;
                        }
                        if (updated.isEmpty()) {
                            if (dropMode == DropMode.SOFT) {
                                throw new IllegalArgumentException("Cannot soft drop an interval that leaves the lifetime empty");
                            }
                            propsToRemove.add(vp);
                        } else {
                            validateVertexPropertyLifetime(vertex, updated);
                            propsToUpdate.put(vp, updated);
                        }
                    }
                }
                for (final Map.Entry<VertexProperty<Object>, Lifetime> entry : propsToUpdate.entrySet()) {
                    entry.getValue().attachTo(entry.getKey());
                }
                propsToRemove.forEach(VertexProperty::remove);
            } else {
                applyVertexLifetimeWithCascade(vertex, finalLifetime);
            }
        } else if (element instanceof Edge) {
            final Edge edge = (Edge) element;

            // For edges, validate that both vertices exist for the edge's full lifetime.
            if (validateEdgeLifetime(edge, finalLifetime)) {
                finalLifetime.attachTo(edge);
            } else {
                throw new IllegalArgumentException(
                        "Cannot " + operationVerb() + " edge lifetime [" + finalLifetime.getStartDate() + ", " + finalLifetime.getEndDate() +
                                "] because one or both vertices do not exist during this time period.");
            }
        } else if (element instanceof VertexProperty) {
            final VertexProperty<?> vp = (VertexProperty<?>) element;
            validateVertexPropertyLifetime(vp.element(), finalLifetime);
            finalLifetime.attachTo(element);
        }
    }

    /**
     * Updates a vertex's lifetime and cascades the new bounds to timed incident edges and timed
     * vertex properties so they remain within a subspace of the vertex's lifetime.
     *
     * <p>All updates and removals are planned and validated before any graph mutation occurs so
     * {@link DropMode#SOFT} failures never leave the graph partially updated.</p>
     */
    private void applyVertexLifetimeWithCascade(final Vertex vertex, final Lifetime finalVertexLifetime) {
        final Set<Edge> incidentEdges = new LinkedHashSet<>();
        final Iterator<Edge> edgeIter = vertex.edges(Direction.BOTH);
        try {
            while (edgeIter.hasNext()) {
                incidentEdges.add(edgeIter.next());
            }
        } finally {
            CloseableIterator.closeIterator(edgeIter);
        }

        final Map<Edge, Lifetime> edgesToUpdate = new LinkedHashMap<>();
        final List<Edge> edgesToRemove = new ArrayList<>();

        for (final Edge edge : incidentEdges) {
            final Vertex otherVertex = edge.outVertex().equals(vertex) ? edge.inVertex() : edge.outVertex();
            final Lifetime maxAllowedEdgeLifetime = (!otherVertex.equals(vertex) && Lifetime.hasLifetimeProperties(otherVertex))
                    ? finalVertexLifetime.intersection(Lifetime.fromProperties(otherVertex))
                    : finalVertexLifetime;

            if (!Lifetime.hasLifetimeProperties(edge)) {
                if (maxAllowedEdgeLifetime.isEmpty()) {
                    if (dropMode == DropMode.SOFT) {
                        throw new IllegalArgumentException(
                                "Cannot " + operationVerb() + " vertex lifetime [" + finalVertexLifetime.getStartDate() + ", " +
                                        finalVertexLifetime.getEndDate() + "] because incident edge " + edge.id() +
                                        " would have an empty lifetime.");
                    }
                    edgesToRemove.add(edge);
                }
                continue;
            }
            final Lifetime edgeLifetime = Lifetime.fromProperties(edge);
            final Lifetime updatedEdgeLifetime = edgeLifetime.intersection(maxAllowedEdgeLifetime);
            if (updatedEdgeLifetime.isEmpty()) {
                if (dropMode == DropMode.SOFT) {
                    throw new IllegalArgumentException(
                            "Cannot " + operationVerb() + " vertex lifetime [" + finalVertexLifetime.getStartDate() + ", " +
                                    finalVertexLifetime.getEndDate() + "] because incident edge " + edge.id() +
                                    " would have an empty lifetime.");
                }
                edgesToRemove.add(edge);
            } else if (!updatedEdgeLifetime.equals(edgeLifetime)) {
                edgesToUpdate.put(edge, updatedEdgeLifetime);
            }
        }

        final Map<VertexProperty<?>, Lifetime> propertiesToUpdate = new LinkedHashMap<>();
        final List<VertexProperty<?>> propertiesToRemove = new ArrayList<>();

        final Iterator<VertexProperty<Object>> vpIter = vertex.properties();
        try {
            while (vpIter.hasNext()) {
                final VertexProperty<Object> vp = vpIter.next();
                if (isSystemLifetimeProperty(vp.key()) || !Lifetime.hasLifetimeProperties(vp)) {
                    continue;
                }
                final Lifetime vpLifetime = Lifetime.fromProperties(vp);
                final Lifetime updatedVpLifetime = vpLifetime.intersection(finalVertexLifetime);
                if (updatedVpLifetime.isEmpty()) {
                    if (dropMode == DropMode.SOFT) {
                        throw new IllegalArgumentException(
                                "Cannot " + operationVerb() + " vertex lifetime [" + finalVertexLifetime.getStartDate() + ", " +
                                        finalVertexLifetime.getEndDate() + "] because vertex property '" + vp.key() +
                                        "' would have an empty lifetime.");
                    }
                    propertiesToRemove.add(vp);
                } else if (!updatedVpLifetime.equals(vpLifetime)) {
                    propertiesToUpdate.put(vp, updatedVpLifetime);
                }
            }
        } finally {
            CloseableIterator.closeIterator(vpIter);
        }

        edgesToUpdate.forEach((edge, lt) -> lt.attachTo(edge));
        edgesToRemove.forEach(Edge::remove);
        propertiesToUpdate.forEach((vp, lt) -> lt.attachTo(vp));
        propertiesToRemove.forEach(VertexProperty::remove);
        finalVertexLifetime.attachTo(vertex);
    }

    private Lifetime resolveCurrentLifetimeForDrop(final Element element) {
        if (Lifetime.hasLifetimeProperties(element)) {
            return Lifetime.fromProperties(element);
        }
        if (element instanceof Edge) {
            final Edge edge = (Edge) element;
            return Lifetime.fromProperties(edge.outVertex())
                    .intersection(Lifetime.fromProperties(edge.inVertex()));
        }
        if (element instanceof VertexProperty) {
            final VertexProperty<?> vp = (VertexProperty<?>) element;
            return Lifetime.fromProperties(vp.element());
        }
        return Lifetime.fromProperties(element);
    }

    private static boolean isSystemLifetimeProperty(final String key) {
        return Lifetime.START_TIME.equals(key)
                || Lifetime.END_TIME.equals(key)
                || Lifetime.TEMPORAL_INTERVALS.equals(key);
    }

    private String operationVerb() {
        if (mode == LifetimeMode.ADD) {
            return "add an interval to";
        }
        if (mode == LifetimeMode.DROP) {
            return "drop an interval from";
        }
        return "set";
    }

    private void validateVertexPropertyLifetime(final Vertex vertex, final Lifetime propertyLifetime) {
        if (!containsLifetime(vertex, propertyLifetime)) {
            throw new IllegalArgumentException(
                    "Cannot " + operationVerb() + " vertex property lifetime [" + propertyLifetime.getStartDate() + ", " +
                            propertyLifetime.getEndDate() + "] because the parent vertex does not exist during this time period.");
        }
    }

    private boolean validateEdgeLifetime(final Edge edge, final Lifetime edgeLifetime) {
        final Vertex inVertex = edge.inVertex();
        final Vertex outVertex = edge.outVertex();

        return containsLifetime(inVertex, edgeLifetime) &&
                containsLifetime(outVertex, edgeLifetime);
    }

    private boolean containsLifetime(final Vertex vertex, final Lifetime childLifetime) {
        if (!Lifetime.hasLifetimeProperties(vertex))
            return true;

        final Lifetime vertexLifetime = Lifetime.fromProperties(vertex);
        return vertexLifetime.contains(childLifetime);
    }

    private Lifetime resolveLifetime(final Traverser.Admin<S> traverser) {
        if (null != this.lifetime)
            return this.lifetime;

        if (this.useTemporalParameters)
            return resolveTemporalParameters(traverser);

        final Object value = TraversalUtil.apply(traverser, this.lifetimeTraversal);
        if (!(value instanceof Lifetime))
            throw new IllegalArgumentException("The lifetime traversal must produce a Lifetime, but produced " +
                    (value == null ? "null" : value.getClass().getName()));

        return (Lifetime) value;
    }

    private Lifetime resolveTemporalParameters(final Traverser.Admin<S> traverser) {
        final Object resolvedStartTime = null == this.startTimeTraversal ?
                this.startTime :
                TraversalUtil.apply(traverser, this.startTimeTraversal);
        final Object resolvedEndTime = null == this.endTimeTraversal ?
                this.endTime :
                TraversalUtil.apply(traverser, this.endTimeTraversal);

        if (resolvedStartTime instanceof Lifetime && null == resolvedEndTime)
            return (Lifetime) resolvedStartTime;

        return Lifetime.from(resolvedStartTime, resolvedEndTime);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <S, E> List<Traversal.Admin<S, E>> getLocalChildren() {
        final List<Traversal.Admin<S, E>> children = new ArrayList<>();

        if (null != this.lifetimeTraversal)
            children.add((Traversal.Admin<S, E>) this.lifetimeTraversal);
        if (null != this.startTimeTraversal)
            children.add((Traversal.Admin<S, E>) this.startTimeTraversal);
        if (null != this.endTimeTraversal)
            children.add((Traversal.Admin<S, E>) this.endTimeTraversal);

        return children;
    }

    @Override
    public Set<TraverserRequirement> getRequirements() {
        return this.getSelfAndChildRequirements(TraverserRequirement.OBJECT);
    }

    @Override
    public void setTraversal(final Traversal.Admin<?, ?> parentTraversal) {
        super.setTraversal(parentTraversal);
        if (null != this.lifetimeTraversal)
            this.integrateChild(this.lifetimeTraversal);
        if (null != this.startTimeTraversal)
            this.integrateChild(this.startTimeTraversal);
        if (null != this.endTimeTraversal)
            this.integrateChild(this.endTimeTraversal);
    }

    @Override
    public LifetimeStep<S> clone() {
        final LifetimeStep<S> clone = (LifetimeStep<S>) super.clone();
        if (null != this.lifetimeTraversal)
            clone.lifetimeTraversal = this.lifetimeTraversal.clone();
        if (null != this.startTimeTraversal)
            clone.startTimeTraversal = this.startTimeTraversal.clone();
        if (null != this.endTimeTraversal)
            clone.endTimeTraversal = this.endTimeTraversal.clone();
        return clone;
    }

    public Lifetime getLifetime() {
        return this.lifetime;
    }

    public Traversal.Admin<S, ?> getLifetimeTraversal() {
        return this.lifetimeTraversal;
    }
}
