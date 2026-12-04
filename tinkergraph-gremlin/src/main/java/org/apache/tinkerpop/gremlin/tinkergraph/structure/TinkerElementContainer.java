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
package org.apache.tinkerpop.gremlin.tinkergraph.structure;

import org.apache.tinkerpop.gremlin.structure.temporal.Lifetime;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Container to store the value of an element which can be specific to each transaction.
 * Responsible for transactional operations for the element that stores.
 * @param <T> type of element to store.
 */
final class TinkerElementContainer<T extends TinkerElement> {
    private static final long UNOBSERVED = Long.MIN_VALUE;
    private static final long ABSENT_OR_DELETED = Long.MIN_VALUE + 1;

    /**
     * Committed value of element.
     */
    private volatile T element;
    /**
     * Id of element. Used if element is removed or set to {@code null}.
     */
    private Object elementId;
    /**
     * Used to separate deleted elements from {@code null} ones.
     */
    private volatile boolean isDeleted = false;
    /**
     * Value of elements updated in current transaction.
     */
    private final ThreadLocal<T> transactionUpdatedValue = ThreadLocal.withInitial(() -> null);
    /**
     * Marker for element deleted in current transaction.
     */
    private final ThreadLocal<Boolean> isDeletedInTx = ThreadLocal.withInitial(() -> false);

    /**
     * Marker for element modified in current transaction.
     */
    private final ThreadLocal<Boolean> isModifiedInTx = ThreadLocal.withInitial(() -> false);

    /**
     * Marker for element read in current transaction.
     */
    private final ThreadLocal<Boolean> isReadInTx = ThreadLocal.withInitial(() -> false);

    /**
     * Committed version (or {@link #ABSENT_OR_DELETED}) first observed by the current transaction.
     */
    private final ThreadLocal<Long> observedVersion = ThreadLocal.withInitial(() -> UNOBSERVED);

    /**
     * Count of usages of container in different transactions.
     * Needed to understand whether this element is used in other transactions or it can be deleted during rollback.
     */
    private final AtomicInteger usesInTransactions = new AtomicInteger(0);

    /**
     * Used to protect container from simultaneous modification in different transactions.
     */
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * Monotonic graph-level commit sequence number of the last commit that updated this container.
     */
    private volatile long lastCommitSeq = 0L;

    /**
     * Monotonic graph-level commit sequence number when the current live element in this container was created.
     */
    private volatile long createdCommitSeq = 0L;

    /**
     * Monotonic graph-level commit sequence number of the last commit that created, deleted, or modified temporal
     * lifetime state on this container.
     */
    private volatile long lastTemporalCommitSeq = 0L;

    /**
     * Previous committed effective lifetime prior to the last temporal modification/deletion on this container.
     */
    private volatile Lifetime prevTemporalLifetime = null;

    /**
     * Constructor only requires the element id to be stored.
     * @param elementId id of element to store.
     */
    public TinkerElementContainer(final Object elementId) {
        this.elementId = elementId;
    }

    /**
     * Get transaction specific value of stored element.
     */
    public T get() {
        if (isDeletedInTx.get()) return null;
        if (transactionUpdatedValue.get() != null) return transactionUpdatedValue.get();
        if (isDeleted) return null;
        return element;
    }

    private long currentCommittedState() {
        final T current = element;
        return (isDeleted || current == null) ? ABSENT_OR_DELETED : current.version();
    }

    private void recordBaselineIfUnobserved() {
        if (observedVersion.get() == UNOBSERVED) {
            observedVersion.set(currentCommittedState());
        }
    }

    public T getWithClone(final TinkerTransaction tx) {
        if (isDeletedInTx.get()) return null;
        if (transactionUpdatedValue.get() != null) return transactionUpdatedValue.get();
        final T current = element;
        if (isDeleted || null == current) return null;
        if (tx != null && createdCommitSeq > tx.getStartSequence()) return null;

        recordBaselineIfUnobserved();
        final T cloned = (T) current.clone();
        transactionUpdatedValue.set(cloned);

        if (!isReadInTx.get()) {
            isReadInTx.set(true);
            usesInTransactions.incrementAndGet();
            tx.markRead(this);
        }

        return cloned;
    }

    /**
     * Get current committed value of stored element.
     */
    public T getUnmodified() {
        return element;
    }

    /**
     * Get modified in the current transaction value of stored element.
     */
    public T getModified() {
        return transactionUpdatedValue.get();
    }

    /**
     * Get id of stored element.
     */
    public Object getElementId() {
        return elementId;
    }

    /**
     * Needed to understand if the element has changed in the current transaction
     */
    public boolean isChanged() {
        return isDeletedInTx.get() || isModifiedInTx.get() && transactionUpdatedValue.get() != null;
    }

    /**
     * Used to understand if the element has deleted in the current transaction
     */
    public boolean isDeleted() { return isDeleted || isDeletedInTx.get(); }

    /**
     * Mark element as deleted in the current transaction.
     */
    public void markDeleted(final TinkerTransaction tx) {
        recordBaselineIfUnobserved();
        if (!isDeletedInTx.get()) {
            usesInTransactions.incrementAndGet();
            isDeletedInTx.set(true);
            tx.markChanged(this);
        }
    }

    /**
     * Atomically reserves this container for a draft write in the current transaction so concurrent container
     * eviction cannot remove it before {@link #setDraft(TinkerElement, TinkerTransaction)} completes.
     */
    void reserveForAdd() {
        recordBaselineIfUnobserved();
        if (isDeletedInTx.get()) {
            isDeletedInTx.set(false);
            usesInTransactions.decrementAndGet();
        }
        if (!isModifiedInTx.get()) {
            usesInTransactions.incrementAndGet();
            isModifiedInTx.set(true);
        }
    }

    /**
     * Mark element as changed in the current transaction.
     * A copy of the element is made and set as a value in the transaction.
     * @param transactionElement updated element
     * @param tx current transaction
     */
    public void touch(final T transactionElement, final TinkerTransaction tx) {
        if (transactionUpdatedValue.get() == transactionElement && isModifiedInTx.get() && !isDeletedInTx.get()) return;

        setDraft(transactionElement, tx);
    }

    /**
     * Set element value specific to current transaction.
     * @param transactionElement updated element
     * @param tx current transaction
     */
    public void setDraft(final T transactionElement, final TinkerTransaction tx) {
        elementId = transactionElement.id();
        reserveForAdd();
        transactionUpdatedValue.set(transactionElement);
        tx.markChanged(this);
    }

    /**
     * Used to understand if elements was changed by other transaction.
     */
    public boolean updatedOutsideTransaction() {
        final long observed = observedVersion.get();
        if (observed == UNOBSERVED) {
            return false;
        }
        return currentCommittedState() != observed;
    }

    /**
     * Commit changes for the stored element.
     * @param txVersion version of transaction
     */
    public void commit(final long txVersion) {
        updateUsesCount();
        if (isDeletedInTx.get()) {
            // created and deleted in same tx
            if (null != element)
                element.removed = true;
            element = null;
            isDeleted = true;
        } else {
            element = transactionUpdatedValue.get();
            element.currentVersion = txVersion;
            isDeleted = false;
        }
        reset();
    }

    /**
     * Rollback changes for the stored element.
     */
    public void rollback() {
        updateUsesCount();
        reset();
    }

    /**
     * After the transaction is completed, need to reduce the usage counters to be able to delete the container.
     */
    private void updateUsesCount() {
        if (isDeletedInTx.get())
            usesInTransactions.decrementAndGet();
        if (isModifiedInTx.get())
            usesInTransactions.decrementAndGet();
        if (isReadInTx.get())
            usesInTransactions.decrementAndGet();
    }

    /**
     * Used to check if container can be removed or still used by another transaction.
     * Should be used after commit or rollback.
     */
    public boolean canBeRemoved() {
        return usesInTransactions.get() == 0 && (isDeleted || element == null);
    }

    /**
     * Cleanup changes made in the current transaction.
     */
    public void reset() {
        transactionUpdatedValue.remove();
        isDeletedInTx.remove();
        isModifiedInTx.remove();
        isReadInTx.remove();
        observedVersion.remove();
    }

    /**
     * Try to lock container to apply changes to stored element.
     * @return True if lock was successful.
     */
    public boolean tryLock() {
        return lock.tryLock();
    }

    /**
     * Release lock after applying changes.
     */
    public void releaseLock() {
        if (lock.isHeldByCurrentThread())
            lock.unlock();
    }

    public long getLastCommitSeq() {
        return lastCommitSeq;
    }

    public void setLastCommitSeq(final long lastCommitSeq) {
        this.lastCommitSeq = lastCommitSeq;
    }

    public long getCreatedCommitSeq() {
        return createdCommitSeq;
    }

    public void setCreatedCommitSeq(final long createdCommitSeq) {
        this.createdCommitSeq = createdCommitSeq;
    }

    public long getLastTemporalCommitSeq() {
        return lastTemporalCommitSeq;
    }

    public void setLastTemporalCommitSeq(final long lastTemporalCommitSeq) {
        this.lastTemporalCommitSeq = lastTemporalCommitSeq;
    }

    public Lifetime getPrevTemporalLifetime() {
        return prevTemporalLifetime;
    }

    public void setPrevTemporalLifetime(final Lifetime prevTemporalLifetime) {
        this.prevTemporalLifetime = prevTemporalLifetime;
    }

    public boolean isReadInCurrentTx() {
        return isReadInTx.get();
    }
}
