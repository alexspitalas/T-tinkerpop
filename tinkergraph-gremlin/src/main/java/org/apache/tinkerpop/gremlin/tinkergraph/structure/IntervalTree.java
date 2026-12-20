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

import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * An AVL-balanced interval tree that maps half-open temporal intervals {@code [start, end)} to values (TinkerPop
 * elements), paired with a compact end-endpoint {@link TreeMap} index. Nodes are ordered by {@code (start, end)}
 * and augmented with subtree {@code maxEnd}. Insertions and removals are O(log N); stabbing/overlap queries are
 * O(log N + R_overlap), start-anchored queries ({@code succeeds}, {@code metBy}, {@code starts}, {@code startedBy},
 * {@code eq}) are O(log N + R_start), and end-anchored queries ({@code precedes}, {@code meets}, {@code finishes},
 * {@code finishedBy}) are O(log N + R_end) via the secondary end-endpoint index.
 * <p/>
 * All operations are thread-safe.
 */
public class IntervalTree<T> {

    private class Node {
        long start;
        long end;
        long maxEnd;
        int height = 1;
        int subtreeCount = 1;
        Set<T> values;
        Node left;
        Node right;

        Node(long start, long end, T value) {
            this.start = start;
            this.end = end;
            this.maxEnd = end;
            this.values = new HashSet<>();
            this.values.add(value);
        }
    }

    /**
     * Lightweight primitive order-statistic AVL tree tracking exact multiplicities of interval {@code end}
     * timestamps, enabling exact O(log M) candidate-work estimation for end-anchored and overlap queries via
     * the half-open inclusion-exclusion identity {@code |{s < qE}| - |{e <= qS}|}.
     */
    private static final class EndOrderStatTree {
        private static final class EndNode {
            long key;
            int count;
            int subtreeCount;
            int height = 1;
            EndNode left;
            EndNode right;

            EndNode(final long key) {
                this.key = key;
                this.count = 1;
                this.subtreeCount = 1;
            }
        }

        private EndNode root;

        void increment(final long key) {
            root = inc(root, key);
        }

        void decrement(final long key) {
            root = dec(root, key);
        }

        void clear() {
            root = null;
        }

        int totalCount() {
            return size(root);
        }

        int countLessThan(final long boundary) {
            int total = 0;
            EndNode curr = root;
            while (curr != null) {
                if (curr.key < boundary) {
                    total += size(curr.left) + curr.count;
                    curr = curr.right;
                } else {
                    curr = curr.left;
                }
            }
            return total;
        }

        int countLessThanOrEqual(final long boundary) {
            int total = 0;
            EndNode curr = root;
            while (curr != null) {
                if (curr.key <= boundary) {
                    total += size(curr.left) + curr.count;
                    curr = curr.right;
                } else {
                    curr = curr.left;
                }
            }
            return total;
        }

        int countEqual(final long exact) {
            EndNode curr = root;
            while (curr != null) {
                if (exact < curr.key) {
                    curr = curr.left;
                } else if (exact > curr.key) {
                    curr = curr.right;
                } else {
                    return curr.count;
                }
            }
            return 0;
        }

        private static int size(final EndNode n) {
            return n == null ? 0 : n.subtreeCount;
        }

        private static int height(final EndNode n) {
            return n == null ? 0 : n.height;
        }

        private static void update(final EndNode n) {
            n.height = 1 + Math.max(height(n.left), height(n.right));
            n.subtreeCount = n.count + size(n.left) + size(n.right);
        }

        private static EndNode rebalance(final EndNode n) {
            update(n);
            final int bal = height(n.left) - height(n.right);
            if (bal > 1) {
                if (height(n.left.left) < height(n.left.right)) {
                    n.left = rotateLeft(n.left);
                }
                return rotateRight(n);
            }
            if (bal < -1) {
                if (height(n.right.right) < height(n.right.left)) {
                    n.right = rotateRight(n.right);
                }
                return rotateLeft(n);
            }
            return n;
        }

        private static EndNode rotateRight(final EndNode n) {
            final EndNode p = n.left;
            n.left = p.right;
            p.right = n;
            update(n);
            update(p);
            return p;
        }

        private static EndNode rotateLeft(final EndNode n) {
            final EndNode p = n.right;
            n.right = p.left;
            p.left = n;
            update(n);
            update(p);
            return p;
        }

        private EndNode inc(final EndNode n, final long key) {
            if (n == null) {
                return new EndNode(key);
            }
            if (key < n.key) {
                n.left = inc(n.left, key);
            } else if (key > n.key) {
                n.right = inc(n.right, key);
            } else {
                n.count++;
                n.subtreeCount++;
                return n;
            }
            return rebalance(n);
        }

        private EndNode dec(final EndNode n, final long key) {
            if (n == null) {
                return null;
            }
            if (key < n.key) {
                n.left = dec(n.left, key);
            } else if (key > n.key) {
                n.right = dec(n.right, key);
            } else {
                n.count--;
                if (n.count > 0) {
                    n.subtreeCount--;
                    return n;
                }
                if (n.left == null) {
                    return n.right;
                }
                if (n.right == null) {
                    return n.left;
                }
                EndNode succ = n.right;
                while (succ.left != null) {
                    succ = succ.left;
                }
                n.key = succ.key;
                n.count = succ.count;
                n.right = removeMin(n.right);
            }
            return rebalance(n);
        }

        private EndNode removeMin(final EndNode n) {
            if (n.left == null) {
                return n.right;
            }
            n.left = removeMin(n.left);
            return rebalance(n);
        }
    }

    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    private Node root;
    // Maps each distinct end timestamp directly to a single Node (avoiding HashSet allocation in the
    // common singleton case), promoting to a HashSet<Node> only when multiple nodes share the same end.
    private final TreeMap<Long, Object> endIndex = new TreeMap<>();
    private final EndOrderStatTree endStats = new EndOrderStatTree();
    private int pointEntryCount = 0;

    /**
     * Inserts an element associated with a temporal interval into the tree.
     */
    public void put(long start, long end, T value) {
        if (start > end) {
            throw new IllegalArgumentException("Interval start cannot be greater than end: " + start + " > " + end);
        }
        lock.writeLock().lock();
        try {
            root = insert(root, start, end, value);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Removes an element's association with a temporal interval. Nodes that no longer hold any value are deleted.
     */
    public void remove(long start, long end, T value) {
        lock.writeLock().lock();
        try {
            root = remove(root, start, end, value);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Searches for all elements whose interval intersects with the query window [queryStart, queryEnd)
     * under half-open semantics. If queryStart == queryEnd, it evaluates point containment.
     */
    public Set<T> searchOverlaps(long queryStart, long queryEnd) {
        if (queryStart > queryEnd) {
            throw new IllegalArgumentException("Interval queryStart cannot be greater than queryEnd: " + queryStart + " > " + queryEnd);
        }
        final Set<T> result = new HashSet<>();
        lock.readLock().lock();
        try {
            searchOverlaps(root, queryStart, queryEnd, result);
        } finally {
            lock.readLock().unlock();
        }
        return result;
    }

    /**
     * Searches for all elements whose interval ends strictly before {@code boundary} ({@code end < boundary}).
     */
    public Set<T> searchEndingBefore(final long boundary) {
        final Set<T> result = new HashSet<>();
        lock.readLock().lock();
        try {
            searchEndingBefore(root, boundary, result);
        } finally {
            lock.readLock().unlock();
        }
        return result;
    }

    /**
     * Searches for all elements whose interval ends at or before {@code boundary} ({@code end <= boundary}).
     */
    public Set<T> searchEndingAtOrBefore(final long boundary) {
        final Set<T> result = new HashSet<>();
        lock.readLock().lock();
        try {
            searchEndingAtOrBefore(root, boundary, result);
        } finally {
            lock.readLock().unlock();
        }
        return result;
    }

    /**
     * Searches for all elements whose interval ends exactly at {@code exactEnd} ({@code end == exactEnd}).
     */
    public Set<T> searchByEndTime(final long exactEnd) {
        final Set<T> result = new HashSet<>();
        lock.readLock().lock();
        try {
            searchByEndTime(root, exactEnd, result);
        } finally {
            lock.readLock().unlock();
        }
        return result;
    }

    /**
     * Searches for all elements whose interval starts strictly after {@code boundary} ({@code start > boundary}).
     */
    public Set<T> searchStartingAfter(final long boundary) {
        final Set<T> result = new HashSet<>();
        lock.readLock().lock();
        try {
            searchStartingAfter(root, boundary, result);
        } finally {
            lock.readLock().unlock();
        }
        return result;
    }

    /**
     * Searches for all elements whose interval starts at or after {@code boundary} ({@code start >= boundary}).
     */
    public Set<T> searchStartingAtOrAfter(final long boundary) {
        final Set<T> result = new HashSet<>();
        lock.readLock().lock();
        try {
            searchStartingAtOrAfter(root, boundary, result);
        } finally {
            lock.readLock().unlock();
        }
        return result;
    }

    /**
     * Searches for all elements whose interval starts exactly at {@code exactStart} ({@code start == exactStart}).
     */
    public Set<T> searchByStartTime(final long exactStart) {
        final Set<T> result = new HashSet<>();
        lock.readLock().lock();
        try {
            searchByStartTime(root, exactStart, result);
        } finally {
            lock.readLock().unlock();
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private void addToEndIndex(final Node node) {
        final Object existing = endIndex.get(node.end);
        if (existing == null) {
            endIndex.put(node.end, node);
        } else if (existing instanceof IntervalTree.Node) {
            if (existing != node) {
                final Set<Node> bucket = new HashSet<>(4);
                bucket.add((Node) existing);
                bucket.add(node);
                endIndex.put(node.end, bucket);
            }
        } else {
            ((Set<Node>) existing).add(node);
        }
    }

    @SuppressWarnings("unchecked")
    private void removeFromEndIndex(final Node node) {
        final Object existing = endIndex.get(node.end);
        if (existing == null) {
            return;
        }
        if (existing == node) {
            endIndex.remove(node.end);
        } else if (existing instanceof Set) {
            final Set<Node> bucket = (Set<Node>) existing;
            bucket.remove(node);
            if (bucket.isEmpty()) {
                endIndex.remove(node.end);
            } else if (bucket.size() == 1) {
                endIndex.put(node.end, bucket.iterator().next());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void collectEndBucket(final Object entry, final Set<T> result) {
        if (entry instanceof IntervalTree.Node) {
            result.addAll(((Node) entry).values);
        } else if (entry instanceof Set) {
            for (final Node n : (Set<Node>) entry) {
                result.addAll(n.values);
            }
        }
    }

    private void searchEndingBefore(final Node node, final long boundary, final Set<T> result) {
        for (final Object entry : endIndex.headMap(boundary, false).values()) {
            collectEndBucket(entry, result);
        }
    }

    private void searchEndingAtOrBefore(final Node node, final long boundary, final Set<T> result) {
        for (final Object entry : endIndex.headMap(boundary, true).values()) {
            collectEndBucket(entry, result);
        }
    }

    private void searchByEndTime(final Node node, final long exactEnd, final Set<T> result) {
        final Object entry = endIndex.get(exactEnd);
        if (entry != null) {
            collectEndBucket(entry, result);
        }
    }

    private void searchStartingAfter(final Node node, final long boundary, final Set<T> result) {
        if (node == null) return;
        if (node.start > boundary) {
            searchStartingAfter(node.left, boundary, result);
            result.addAll(node.values);
            searchStartingAfter(node.right, boundary, result);
        } else {
            searchStartingAfter(node.right, boundary, result);
        }
    }

    private void searchStartingAtOrAfter(final Node node, final long boundary, final Set<T> result) {
        if (node == null) return;
        if (node.start >= boundary) {
            searchStartingAtOrAfter(node.left, boundary, result);
            result.addAll(node.values);
            searchStartingAtOrAfter(node.right, boundary, result);
        } else {
            searchStartingAtOrAfter(node.right, boundary, result);
        }
    }

    private void searchByStartTime(final Node node, final long exactStart, final Set<T> result) {
        if (node == null) return;
        if (exactStart < node.start) {
            searchByStartTime(node.left, exactStart, result);
        } else if (exactStart > node.start) {
            searchByStartTime(node.right, exactStart, result);
        } else {
            searchByStartTime(node.left, exactStart, result);
            result.addAll(node.values);
            searchByStartTime(node.right, exactStart, result);
        }
    }

    /**
     * The height of the tree, 0 when empty. Mainly useful to verify that the tree stays balanced.
     */
    int height() {
        lock.readLock().lock();
        try {
            return height(root);
        } finally {
            lock.readLock().unlock();
        }
    }

    public boolean isEmpty() {
        lock.readLock().lock();
        try {
            return root == null;
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Exact total number of indexed (interval, element) entries in O(1) time.
     */
    public int totalEntries() {
        lock.readLock().lock();
        try {
            return subtreeCount(root);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Exact O(log M) count of interval entries with {@code start < boundary}.
     */
    public int countStartingBefore(final long boundary) {
        lock.readLock().lock();
        try {
            return countStartingBeforeUnlocked(boundary);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Exact O(log M) count of interval entries with {@code start <= boundary}.
     */
    public int countStartingAtOrBefore(final long boundary) {
        lock.readLock().lock();
        try {
            return countStartingAtOrBeforeUnlocked(boundary);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Exact O(log M) count of interval entries with {@code start > boundary}.
     */
    public int countStartingAfter(final long boundary) {
        lock.readLock().lock();
        try {
            return subtreeCount(root) - countStartingAtOrBeforeUnlocked(boundary);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Exact O(log M) count of interval entries with {@code start >= boundary}.
     */
    public int countStartingAtOrAfter(final long boundary) {
        lock.readLock().lock();
        try {
            return subtreeCount(root) - countStartingBeforeUnlocked(boundary);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Exact O(log M) count of interval entries with {@code start == exactStart}.
     */
    public int countByStartTime(final long exactStart) {
        lock.readLock().lock();
        try {
            return countStartingAtOrBeforeUnlocked(exactStart) - countStartingBeforeUnlocked(exactStart);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Exact O(log M) count of interval entries with {@code end < boundary}.
     */
    public int countEndingBefore(final long boundary) {
        lock.readLock().lock();
        try {
            return endStats.countLessThan(boundary);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Exact O(log M) count of interval entries with {@code end <= boundary}.
     */
    public int countEndingAtOrBefore(final long boundary) {
        lock.readLock().lock();
        try {
            return endStats.countLessThanOrEqual(boundary);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Exact O(log M) count of interval entries with {@code end == exactEnd}.
     */
    public int countByEndTime(final long exactEnd) {
        lock.readLock().lock();
        try {
            return endStats.countEqual(exactEnd);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Exact O(log M) count of interval entries intersecting {@code [queryStart, queryEnd)} using the
     * half-open inclusion-exclusion identity {@code |{s < queryEnd}| - |{e <= queryStart}|} (for
     * {@code queryStart < queryEnd}, exact whenever all stored intervals satisfy {@code s < e}).
     */
    public int countOverlaps(final long queryStart, final long queryEnd) {
        if (queryStart > queryEnd) {
            throw new IllegalArgumentException("Interval queryStart cannot be greater than queryEnd: " + queryStart + " > " + queryEnd);
        }
        lock.readLock().lock();
        try {
            if (root == null) {
                return 0;
            }
            if (isUnboundedRange(queryStart, queryEnd)) {
                return subtreeCount(root);
            }
            if (queryStart == queryEnd) {
                final int sLe = countStartingAtOrBeforeUnlocked(queryStart);
                final int eExcluded = pointEntryCount == 0
                        ? endStats.countLessThanOrEqual(queryStart)
                        : endStats.countLessThan(queryStart);
                return Math.max(0, sLe - eExcluded);
            }
            final int sLt = countStartingBeforeUnlocked(queryEnd);
            final int eExcluded = pointEntryCount == 0
                    ? endStats.countLessThanOrEqual(queryStart)
                    : endStats.countLessThan(queryStart);
            return Math.max(0, sLt - eExcluded);
        } finally {
            lock.readLock().unlock();
        }
    }

    private int countStartingBeforeUnlocked(final long boundary) {
        int total = 0;
        Node curr = root;
        while (curr != null) {
            if (curr.start < boundary) {
                total += subtreeCount(curr.left) + curr.values.size();
                curr = curr.right;
            } else {
                curr = curr.left;
            }
        }
        return total;
    }

    private int countStartingAtOrBeforeUnlocked(final long boundary) {
        int total = 0;
        Node curr = root;
        while (curr != null) {
            if (curr.start <= boundary) {
                total += subtreeCount(curr.left) + curr.values.size();
                curr = curr.right;
            } else {
                curr = curr.left;
            }
        }
        return total;
    }

    private int subtreeCount(final Node node) {
        return node == null ? 0 : node.subtreeCount;
    }

    private static int compare(long start, long end, long otherStart, long otherEnd) {
        final int c = Long.compare(start, otherStart);
        return c != 0 ? c : Long.compare(end, otherEnd);
    }

    private Node insert(Node node, long start, long end, T value) {
        if (node == null) {
            final Node created = new Node(start, end, value);
            addToEndIndex(created);
            endStats.increment(end);
            if (start == end) {
                pointEntryCount++;
            }
            return created;
        }

        final int c = compare(start, end, node.start, node.end);
        if (c == 0) {
            if (node.values.add(value)) {
                endStats.increment(end);
                if (start == end) {
                    pointEntryCount++;
                }
                update(node);
            }
            return node;
        } else if (c < 0) {
            node.left = insert(node.left, start, end, value);
        } else {
            node.right = insert(node.right, start, end, value);
        }

        return rebalance(node);
    }

    private Node remove(Node node, long start, long end, T value) {
        if (node == null) return null;

        final int c = compare(start, end, node.start, node.end);
        if (c < 0) {
            node.left = remove(node.left, start, end, value);
        } else if (c > 0) {
            node.right = remove(node.right, start, end, value);
        } else {
            if (node.values.remove(value)) {
                endStats.decrement(end);
                if (start == end) {
                    pointEntryCount--;
                }
            }
            if (node.values.isEmpty()) {
                if (node.left == null) {
                    removeFromEndIndex(node);
                    return node.right;
                }
                if (node.right == null) {
                    removeFromEndIndex(node);
                    return node.left;
                }

                // two children: replace by the in-order successor, keeping endIndex synchronized
                final Node successor = min(node.right);
                removeFromEndIndex(node);
                removeFromEndIndex(successor);
                node.start = successor.start;
                node.end = successor.end;
                node.values = successor.values;
                addToEndIndex(node);
                node.right = removeMin(node.right);
            }
        }

        return rebalance(node);
    }

    private Node min(Node node) {
        while (node.left != null) node = node.left;
        return node;
    }

    private Node removeMin(Node node) {
        if (node.left == null) return node.right;
        node.left = removeMin(node.left);
        return rebalance(node);
    }

    private static boolean isUnboundedRange(long start, long end) {
        return start <= Lifetime.MIN_MILLIS && end >= Lifetime.MAX_MILLIS;
    }

    private static boolean overlaps(long nodeStart, long nodeEnd, long queryStart, long queryEnd) {
        if (isUnboundedRange(nodeStart, nodeEnd) || isUnboundedRange(queryStart, queryEnd)) {
            return true;
        }
        if (queryStart == queryEnd) {
            // Point query
            if (nodeStart == nodeEnd) return nodeStart == queryStart;
            return nodeStart <= queryStart && queryStart < nodeEnd;
        }
        if (nodeStart == nodeEnd) {
            // Point node in tree
            return queryStart <= nodeStart && nodeStart < queryEnd;
        }
        // Standard half-open intervals [nodeStart, nodeEnd) and [queryStart, queryEnd)
        return nodeStart < queryEnd && queryStart < nodeEnd;
    }

    private void searchOverlaps(Node node, long start, long end, Set<T> result) {
        if (node == null) return;

        // Subtree pruning:
        // All intervals in this subtree end at or before node.maxEnd.
        // Because the tree may contain instantaneous point intervals [t, t] (which overlap [t, end) when t == start),
        // we can only prune when start > node.maxEnd.
        if (start > node.maxEnd) return;

        searchOverlaps(node.left, start, end, result);

        if (overlaps(node.start, node.end, start, end)) {
            result.addAll(node.values);
        }

        // The right subtree only holds intervals starting at or after node.start.
        // For an interval query (start < end), an overlap requires interval.start < end,
        // so we only recurse if end > node.start (unless the query itself is UNBOUNDED, which includes Long.MAX_VALUE).
        // For a point query (start == end), an overlap requires interval.start <= end,
        // so we only recurse if end >= node.start.
        boolean canRightOverlap = (start == end || isUnboundedRange(start, end)) ? (end >= node.start) : (end > node.start);
        if (canRightOverlap) {
            searchOverlaps(node.right, start, end, result);
        }
    }

    private int height(Node node) {
        return node == null ? 0 : node.height;
    }

    private void update(Node node) {
        node.height = 1 + Math.max(height(node.left), height(node.right));
        node.subtreeCount = node.values.size() + subtreeCount(node.left) + subtreeCount(node.right);
        node.maxEnd = node.end;
        if (node.left != null && node.maxEnd < node.left.maxEnd) node.maxEnd = node.left.maxEnd;
        if (node.right != null && node.maxEnd < node.right.maxEnd) node.maxEnd = node.right.maxEnd;
    }

    private Node rebalance(Node node) {
        update(node);
        final int balance = height(node.left) - height(node.right);
        if (balance > 1) {
            if (height(node.left.left) < height(node.left.right)) node.left = rotateLeft(node.left);
            return rotateRight(node);
        }
        if (balance < -1) {
            if (height(node.right.right) < height(node.right.left)) node.right = rotateRight(node.right);
            return rotateLeft(node);
        }
        return node;
    }

    private Node rotateRight(Node node) {
        final Node pivot = node.left;
        node.left = pivot.right;
        pivot.right = node;
        update(node);
        update(pivot);
        return pivot;
    }

    private Node rotateLeft(Node node) {
        final Node pivot = node.right;
        node.right = pivot.left;
        pivot.left = node;
        update(node);
        update(pivot);
        return pivot;
    }
}
