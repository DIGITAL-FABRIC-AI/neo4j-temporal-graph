/*
 * Copyright (c) 2026 Ashley Dunfield, Digital Fabric
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package org.neo4j.temporal;

import org.neo4j.graphdb.*;
import org.neo4j.procedure.*;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Cypher procedures implementing AS OF query semantics for the Neo4j temporal
 * graph reference implementation (NEP-001).
 *
 * <h3>These procedures are a reference implementation, not a production API.</h3>
 *
 * <p>They demonstrate what native {@code AS OF} support would look like at the
 * procedure level. The goal is to prove the semantics are correct and useful
 * on real production data, and to provide a working API while awaiting native
 * Cypher syntax support.</p>
 *
 * <h3>AS OF semantics</h3>
 * <p>A relationship is considered active at a given date if:</p>
 * <ul>
 *   <li>{@code effective_date} is null OR {@code effective_date <= asOf}</li>
 *   <li>{@code end_date} is null OR {@code end_date >= asOf}</li>
 * </ul>
 *
 * <h3>Usage comparison</h3>
 * <pre>
 * -- Current (manual temporal filter — verbose, error-prone):
 * MATCH (w:Well {wellId: $id})-[r:OWNED_BY]->(c:Company)
 * WHERE (r.effective_date IS NULL OR r.effective_date &lt;= $asOf)
 *   AND (r.end_date IS NULL OR r.end_date &gt;= $asOf)
 * RETURN c.name
 *
 * -- With this reference implementation:
 * MATCH (w:Well {wellId: $id})
 * CALL temporal.asOf.relationships(w, 'OWNED_BY', $asOf)
 * YIELD rel, other
 * RETURN other.name
 *
 * -- What native support would look like (proposed):
 * MATCH (w:Well {wellId: $id})-[r:OWNED_BY]->(c:Company) AS OF $asOf
 * RETURN c.name
 * </pre>
 *
 * @author Ashley Dunfield
 * @see TemporalFilter
 * @see TemporalFunctions
 */
public class TemporalProcedures {

    @Context
    public GraphDatabaseService db;

    @Context
    public Transaction tx;

    // ── Output record types ─────────────────────────────────────────────────

    /**
     * Output record for relationship-level AS OF results.
     */
    public static class RelationshipResult {
        /** The relationship that was active at the given date. */
        public Relationship rel;
        /** The node at the other end of the relationship from the start node. */
        public Node other;
        /** The relationship's effective_date property (may be null). */
        public Object effectiveDate;
        /** The relationship's end_date property (may be null). */
        public Object endDate;

        public RelationshipResult(Relationship rel, Node startNode) {
            this.rel = rel;
            this.other = rel.getStartNode().equals(startNode)
                    ? rel.getEndNode()
                    : rel.getStartNode();
            this.effectiveDate = rel.getProperty(TemporalFilter.PROP_EFFECTIVE_DATE, null);
            this.endDate = rel.getProperty(TemporalFilter.PROP_END_DATE, null);
        }
    }

    /**
     * Output record for path traversal results.
     */
    public static class PathResult {
        /** Ordered list of nodes in the temporal path. */
        public List<Node> nodes;
        /** Ordered list of relationships in the temporal path (all active at asOf). */
        public List<Relationship> relationships;
        /** Length of the path (number of relationships). */
        public long length;

        public PathResult(List<Node> nodes, List<Relationship> relationships) {
            this.nodes = nodes;
            this.relationships = relationships;
            this.length = relationships.size();
        }
    }

    /**
     * Output record for temporal change events.
     */
    public static class ChangeEvent {
        /** The date on which this relationship's state changed. */
        public Object changeDate;
        /** Type of change: 'START' (relationship became active) or 'END' (became inactive). */
        public String changeType;
        /** The relationship that changed. */
        public Relationship rel;
        /** The node at the other end of the relationship. */
        public Node other;

        public ChangeEvent(Object changeDate, String changeType, Relationship rel, Node startNode) {
            this.changeDate = changeDate;
            this.changeType = changeType;
            this.rel = rel;
            this.other = rel.getStartNode().equals(startNode)
                    ? rel.getEndNode()
                    : rel.getStartNode();
        }
    }

    // ── Procedures ──────────────────────────────────────────────────────────

    /**
     * Returns all relationships of the specified type(s) that were active at
     * the given date, from the perspective of the given node.
     *
     * <p>This is the core AS OF procedure — it replaces the manual
     * {@code WHERE (r.effective_date IS NULL OR r.effective_date <= $asOf) AND ...}
     * filter that developers must write today.</p>
     *
     * <p>If {@code relationshipTypes} is empty or {@code "*"}, all relationship
     * types are considered.</p>
     *
     * @param node              the starting node
     * @param relationshipTypes comma-separated relationship type names, or {@code "*"} for all
     * @param asOf              the date string (ISO-8601: YYYY-MM-DD) to evaluate at
     */
    @Procedure(name = "temporal.asOf.relationships", mode = Mode.READ)
    @Description("Returns relationships of the given type(s) that were active at the given date. "
            + "Replaces manual (effective_date IS NULL OR effective_date <= $date) AND (end_date IS NULL OR end_date >= $date) filters. "
            + "relationshipTypes: comma-separated type names or '*' for all. "
            + "asOf: ISO-8601 date string (YYYY-MM-DD).")
    public Stream<RelationshipResult> relationships(
            @Name("node") Node node,
            @Name(value = "relationshipTypes", defaultValue = "*") String relationshipTypes,
            @Name("asOf") String asOf
    ) {
        LocalDate date = LocalDate.parse(asOf);
        RelationshipType[] types = parseRelationshipTypes(relationshipTypes);

        Iterable<Relationship> rels = types.length == 0
                ? node.getRelationships()
                : node.getRelationships(types);

        return StreamSupport.stream(rels.spliterator(), false)
                .filter(r -> TemporalFilter.activeAt(r, date))
                .map(r -> new RelationshipResult(r, node));
    }

    /**
     * Traverses the graph from a start node, following only relationships that
     * were active at the given date, up to the specified depth.
     *
     * <p>This is the multi-hop equivalent of AS OF — it allows the entire
     * traversal to be temporally consistent without manually filtering each hop.</p>
     *
     * @param startNode         the node to start from
     * @param relationshipTypes comma-separated relationship type names, or {@code "*"} for all
     * @param asOf              the date string (ISO-8601) to evaluate at
     * @param maxDepth          maximum traversal depth (default: 5)
     */
    @Procedure(name = "temporal.asOf.traverse", mode = Mode.READ)
    @Description("Traverses the graph following only relationships active at the given date. "
            + "Returns all reachable paths up to maxDepth. "
            + "Equivalent to a multi-hop MATCH with AS OF applied to every relationship in the pattern.")
    public Stream<PathResult> traverse(
            @Name("startNode") Node startNode,
            @Name(value = "relationshipTypes", defaultValue = "*") String relationshipTypes,
            @Name("asOf") String asOf,
            @Name(value = "maxDepth", defaultValue = "5") long maxDepth
    ) {
        LocalDate date = LocalDate.parse(asOf);
        RelationshipType[] types = parseRelationshipTypes(relationshipTypes);

        List<PathResult> results = new ArrayList<>();
        // DFS traversal — only follow temporally-active relationships
        dfs(startNode, types, date, (int) maxDepth,
                new ArrayList<>(List.of(startNode)),
                new ArrayList<>(),
                new HashSet<>(Set.of(startNode.getElementId())),
                results);

        return results.stream();
    }

    /**
     * Returns all temporal change events for a node's relationships — every
     * date on which a relationship of the specified type became active or inactive.
     *
     * <p>This enables temporal audit queries: "show me the full history of
     * ownership changes for this asset, ordered chronologically."</p>
     *
     * @param node              the node whose relationship history to examine
     * @param relationshipTypes comma-separated relationship type names, or {@code "*"} for all
     */
    @Procedure(name = "temporal.changepoints", mode = Mode.READ)
    @Description("Returns all dates on which a relationship of the given type(s) became active or inactive. "
            + "Use to reconstruct the full temporal history of a node's relationships.")
    public Stream<ChangeEvent> changepoints(
            @Name("node") Node node,
            @Name(value = "relationshipTypes", defaultValue = "*") String relationshipTypes
    ) {
        RelationshipType[] types = parseRelationshipTypes(relationshipTypes);

        Iterable<Relationship> rels = types.length == 0
                ? node.getRelationships()
                : node.getRelationships(types);

        List<ChangeEvent> events = new ArrayList<>();
        for (Relationship rel : rels) {
            Object effectiveDate = rel.getProperty(TemporalFilter.PROP_EFFECTIVE_DATE, null);
            Object endDate = rel.getProperty(TemporalFilter.PROP_END_DATE, null);

            if (effectiveDate != null) {
                events.add(new ChangeEvent(effectiveDate, "START", rel, node));
            }
            if (endDate != null) {
                events.add(new ChangeEvent(endDate, "END", rel, node));
            }
        }

        // Sort by change date
        events.sort(Comparator.comparing(
                e -> {
                    LocalDate d = TemporalFilter.toLocalDate(e.changeDate);
                    return d != null ? d : LocalDate.MIN;
                }
        ));

        return events.stream();
    }

    // ── Internal helpers ────────────────────────────────────────────────────

    /**
     * Depth-first search that follows only temporally-active relationships.
     * Visited set prevents cycles.
     */
    private void dfs(
            Node current,
            RelationshipType[] types,
            LocalDate asOf,
            int remainingDepth,
            List<Node> pathNodes,
            List<Relationship> pathRels,
            Set<String> visited,
            List<PathResult> results
    ) {
        // Record this path if it has at least one relationship
        if (!pathRels.isEmpty()) {
            results.add(new PathResult(new ArrayList<>(pathNodes), new ArrayList<>(pathRels)));
        }

        if (remainingDepth == 0) return;

        Iterable<Relationship> rels = types.length == 0
                ? current.getRelationships(Direction.OUTGOING)
                : current.getRelationships(Direction.OUTGOING, types);

        for (Relationship rel : rels) {
            if (!TemporalFilter.activeAt(rel, asOf)) continue;

            Node next = rel.getEndNode();
            String nextId = next.getElementId();
            if (visited.contains(nextId)) continue;

            visited.add(nextId);
            pathNodes.add(next);
            pathRels.add(rel);

            dfs(next, types, asOf, remainingDepth - 1, pathNodes, pathRels, visited, results);

            pathNodes.remove(pathNodes.size() - 1);
            pathRels.remove(pathRels.size() - 1);
            visited.remove(nextId);
        }
    }

    /**
     * Parses a comma-separated relationship type string.
     * Returns an empty array if the input is {@code "*"} or blank.
     */
    private static RelationshipType[] parseRelationshipTypes(String input) {
        if (input == null || input.isBlank() || "*".equals(input.trim())) {
            return new RelationshipType[0];
        }
        return Arrays.stream(input.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(RelationshipType::withName)
                .toArray(RelationshipType[]::new);
    }
}
