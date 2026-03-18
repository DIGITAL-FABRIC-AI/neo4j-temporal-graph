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

import org.neo4j.graphdb.Relationship;
import org.neo4j.procedure.*;

import java.time.LocalDate;

/**
 * Cypher user functions for temporal graph queries (NEP-001 reference implementation).
 *
 * <p>These inline functions are designed to be used within MATCH/WHERE clauses,
 * providing a concise way to apply temporal filtering to individual relationships
 * without the verbose manual {@code IS NULL OR} pattern.</p>
 *
 * <p>For multi-hop traversal, prefer the {@link TemporalProcedures} procedures
 * which apply temporal filtering at the traversal level.</p>
 *
 * @author Ashley Dunfield
 * @see TemporalProcedures
 * @see TemporalFilter
 */
public class TemporalFunctions {

    /**
     * Returns {@code true} if the relationship was active at the given date.
     *
     * <p>This is the inline equivalent of the AS OF filter. It can be used
     * in a WHERE clause to filter relationships in an existing MATCH pattern:</p>
     *
     * <pre>
     * -- Current verbose pattern:
     * MATCH (w:Well)-[r:OWNED_BY]->(c:Company)
     * WHERE (r.effective_date IS NULL OR r.effective_date &lt;= $asOf)
     *   AND (r.end_date IS NULL OR r.end_date &gt;= $asOf)
     *
     * -- With this function:
     * MATCH (w:Well)-[r:OWNED_BY]->(c:Company)
     * WHERE temporal.activeAt(r, $asOf)
     * </pre>
     *
     * @param rel  the relationship to test
     * @param asOf ISO-8601 date string (YYYY-MM-DD)
     * @return {@code true} if the relationship was active at the given date,
     *         {@code null} if either argument is null
     */
    @UserFunction("temporal.activeAt")
    @Description("Returns true if the relationship was active at the given date. "
            + "Applies AS OF semantics: effective_date <= asOf AND (end_date IS NULL OR end_date >= asOf). "
            + "Relationships with no temporal properties are always considered active. "
            + "asOf: ISO-8601 date string (YYYY-MM-DD).")
    public Boolean activeAt(
            @Name("relationship") Relationship rel,
            @Name("asOf") String asOf
    ) {
        if (rel == null || asOf == null) return null;
        LocalDate date = LocalDate.parse(asOf);
        return TemporalFilter.activeAt(rel, date);
    }

    /**
     * Returns the valid period of a relationship as a human-readable string.
     *
     * <p>Useful for displaying temporal metadata in query results:</p>
     *
     * <pre>
     * MATCH (w:Well)-[r:OWNED_BY]->(c:Company)
     * RETURN c.name, temporal.period(r) AS validPeriod
     * // → "2020-01-15 → 2023-06-30" or "2020-01-15 → present"
     * </pre>
     *
     * @param rel the relationship
     * @return a string like {@code "2020-01-15 → present"} or {@code "unknown → unknown"}
     */
    @UserFunction("temporal.period")
    @Description("Returns a string representation of the relationship's valid time period. "
            + "Format: 'effective_date → end_date' or '(start) → present' if end_date is null.")
    public String period(
            @Name("relationship") Relationship rel
    ) {
        if (rel == null) return null;

        Object effectiveDate = rel.getProperty(TemporalFilter.PROP_EFFECTIVE_DATE, null);
        Object endDate = rel.getProperty(TemporalFilter.PROP_END_DATE, null);

        String start = effectiveDate != null ? effectiveDate.toString() : "(origin)";
        String end = endDate != null ? endDate.toString() : "present";

        return start + " → " + end;
    }

    /**
     * Returns {@code true} if the relationship's valid time period overlaps
     * with the specified date range.
     *
     * <p>Useful for range queries: "was this relationship active at any point
     * during 2023?"</p>
     *
     * <pre>
     * MATCH (w:Well)-[r:OWNED_BY]->(c:Company)
     * WHERE temporal.overlaps(r, '2023-01-01', '2023-12-31')
     * RETURN w.name, c.name, temporal.period(r) AS period
     * </pre>
     *
     * @param rel       the relationship to test
     * @param rangeFrom ISO-8601 date string for the start of the range
     * @param rangeTo   ISO-8601 date string for the end of the range
     * @return {@code true} if the relationship's period overlaps the range
     */
    @UserFunction("temporal.overlaps")
    @Description("Returns true if the relationship was active at any point during the given date range. "
            + "rangeFrom and rangeTo: ISO-8601 date strings (YYYY-MM-DD).")
    public Boolean overlaps(
            @Name("relationship") Relationship rel,
            @Name("rangeFrom") String rangeFrom,
            @Name("rangeTo") String rangeTo
    ) {
        if (rel == null || rangeFrom == null || rangeTo == null) return null;

        LocalDate from = LocalDate.parse(rangeFrom);
        LocalDate to = LocalDate.parse(rangeTo);

        // The relationship overlaps [from, to] if:
        // rel.effective_date <= to AND (rel.end_date IS NULL OR rel.end_date >= from)
        Object rawEffective = rel.getProperty(TemporalFilter.PROP_EFFECTIVE_DATE, null);
        if (rawEffective != null) {
            LocalDate effectiveDate = TemporalFilter.toLocalDate(rawEffective);
            if (effectiveDate != null && effectiveDate.isAfter(to)) {
                return false;  // relationship started after the range ended
            }
        }

        Object rawEnd = rel.getProperty(TemporalFilter.PROP_END_DATE, null);
        if (rawEnd != null) {
            LocalDate endDate = TemporalFilter.toLocalDate(rawEnd);
            if (endDate != null && endDate.isBefore(from)) {
                return false;  // relationship ended before the range started
            }
        }

        return true;
    }
}
