/*
 * Copyright (c) 2026 Ashley Dunfield, Digital Fabric
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.neo4j.temporal;

import org.neo4j.graphdb.Relationship;
import org.neo4j.values.storable.DateValue;
import org.neo4j.values.storable.LocalDateTimeValue;
import org.neo4j.values.storable.TemporalValue;

import java.time.LocalDate;

/**
 * Core temporal filter logic for AS OF semantics.
 *
 * <p>A relationship is considered <em>active at</em> a given point in time if:</p>
 * <ol>
 *   <li>{@code effective_date} is {@code null} OR {@code effective_date <= asOf}</li>
 *   <li>{@code end_date} is {@code null} (open-ended) OR {@code end_date >= asOf}</li>
 * </ol>
 *
 * <p>Relationships with no temporal properties are always considered active
 * (treated as "valid for all time"). This ensures backward compatibility with
 * graphs that do not use temporal annotations.</p>
 *
 * <p>Property name convention: {@code effective_date} and {@code end_date}.
 * These are the most common names in use. Alternate conventions
 * ({@code valid_from}/{@code valid_to}) can be accommodated by the
 * {@link #activeAt(Relationship, LocalDate, String, String)} overload.</p>
 *
 * @author Ashley Dunfield
 * @see TemporalProcedures
 * @see TemporalFunctions
 */
public class TemporalFilter {

    /** Default property name for the start of a relationship's valid period. */
    public static final String PROP_EFFECTIVE_DATE = "effective_date";

    /** Default property name for the end of a relationship's valid period. */
    public static final String PROP_END_DATE = "end_date";

    private TemporalFilter() {}

    /**
     * Returns {@code true} if the relationship was active at the given date,
     * using the default property names {@code effective_date} and {@code end_date}.
     *
     * @param rel   the relationship to test
     * @param asOf  the point in time to evaluate
     * @return {@code true} if active, {@code false} if not
     */
    public static boolean activeAt(Relationship rel, LocalDate asOf) {
        return activeAt(rel, asOf, PROP_EFFECTIVE_DATE, PROP_END_DATE);
    }

    /**
     * Returns {@code true} if the relationship was active at the given date,
     * using the specified property names for the valid time interval.
     *
     * @param rel              the relationship to test
     * @param asOf             the point in time to evaluate
     * @param effectiveProp    property name for the start of the valid period
     * @param endProp          property name for the end of the valid period
     * @return {@code true} if active, {@code false} if not
     */
    public static boolean activeAt(
            Relationship rel,
            LocalDate asOf,
            String effectiveProp,
            String endProp
    ) {
        // Check effective_date: null means "from the beginning of time"
        Object rawEffective = rel.getProperty(effectiveProp, null);
        if (rawEffective != null) {
            LocalDate effectiveDate = toLocalDate(rawEffective);
            if (effectiveDate != null && effectiveDate.isAfter(asOf)) {
                return false;
            }
        }

        // Check end_date: null means "open-ended / still active"
        Object rawEnd = rel.getProperty(endProp, null);
        if (rawEnd != null) {
            LocalDate endDate = toLocalDate(rawEnd);
            if (endDate != null && endDate.isBefore(asOf)) {
                return false;
            }
        }

        return true;
    }

    /**
     * Converts a Neo4j temporal property value to a {@link LocalDate}.
     *
     * <p>Neo4j stores dates as {@link DateValue} or as ISO-8601 strings.
     * Both forms are handled here.</p>
     *
     * @param value the raw property value
     * @return the corresponding {@link LocalDate}, or {@code null} if conversion fails
     */
    static LocalDate toLocalDate(Object value) {
        if (value instanceof LocalDate) {
            return (LocalDate) value;
        }
        if (value instanceof DateValue) {
            return ((DateValue) value).asObjectCopy();
        }
        if (value instanceof LocalDateTimeValue) {
            return ((LocalDateTimeValue) value).asObjectCopy().toLocalDate();
        }
        if (value instanceof String) {
            try {
                return LocalDate.parse((String) value);
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }
}
