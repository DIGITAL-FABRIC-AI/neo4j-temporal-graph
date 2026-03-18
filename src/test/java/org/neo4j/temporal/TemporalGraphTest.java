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

import org.junit.jupiter.api.*;
import org.neo4j.driver.*;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilders;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for the NEP-001 temporal graph reference implementation.
 *
 * <p>The test graph models a well ownership history with three phases:</p>
 * <pre>
 * Well ──[OWNED_BY 2018-01-01 → 2020-06-30]──► Alpha Corp
 * Well ──[OWNED_BY 2020-07-01 → 2022-12-31]──► Beta Inc
 * Well ──[OWNED_BY 2023-01-01 → (present) ]──► Gamma Ltd
 *
 * Well ──[SUBJECT_TO (no dates)]──► Province   (always-active, no temporal props)
 * </pre>
 *
 * <p>This structure lets us test: active relationships at specific points in time,
 * open-ended relationships, relationships with no temporal properties, ownership
 * transitions, and range overlap queries.</p>
 *
 * @author Ashley Dunfield
 */
class TemporalGraphTest {

    private static Neo4j neo4j;
    private static Driver driver;

    @BeforeAll
    static void setUp() {
        neo4j = Neo4jBuilders.newInProcessBuilder()
                .withProcedure(TemporalProcedures.class)
                .withFunction(TemporalFunctions.class)
                .build();
        driver = GraphDatabase.driver(neo4j.boltURI());

        // Build the test graph
        try (Session session = driver.session()) {
            session.run("""
                CREATE (w:Well {wellId: 'W-001', name: 'Turner Valley Well 1'})
                CREATE (alpha:Company {name: 'Alpha Corp'})
                CREATE (beta:Company {name: 'Beta Inc'})
                CREATE (gamma:Company {name: 'Gamma Ltd'})
                CREATE (province:AdministrativeArea {name: 'Alberta', level: 'province'})

                // Three sequential ownership periods
                CREATE (w)-[:OWNED_BY {
                    effective_date: date('2018-01-01'),
                    end_date: date('2020-06-30')
                }]->(alpha)
                CREATE (w)-[:OWNED_BY {
                    effective_date: date('2020-07-01'),
                    end_date: date('2022-12-31')
                }]->(beta)
                CREATE (w)-[:OWNED_BY {
                    effective_date: date('2023-01-01')
                }]->(gamma)

                // Always-active jurisdiction (no temporal properties)
                CREATE (w)-[:SUBJECT_TO]->(province)
                """);
        }
    }

    @AfterAll
    static void tearDown() {
        driver.close();
        neo4j.close();
    }

    // ── temporal.activeAt (function) ─────────────────────────────────────────

    @Test
    @DisplayName("activeAt: Alpha Corp owned well during its period (mid-2019)")
    void activeAt_alphaMidPeriod() {
        try (Session session = driver.session()) {
            var result = session.run("""
                MATCH (w:Well {wellId: 'W-001'})-[r:OWNED_BY]->(c:Company {name: 'Alpha Corp'})
                RETURN temporal.activeAt(r, '2019-06-01') AS active
                """).single();
            assertTrue(result.get("active").asBoolean());
        }
    }

    @Test
    @DisplayName("activeAt: Alpha Corp did NOT own well after its end_date")
    void activeAt_alphaAfterEnd() {
        try (Session session = driver.session()) {
            var result = session.run("""
                MATCH (w:Well {wellId: 'W-001'})-[r:OWNED_BY]->(c:Company {name: 'Alpha Corp'})
                RETURN temporal.activeAt(r, '2021-01-01') AS active
                """).single();
            assertFalse(result.get("active").asBoolean());
        }
    }

    @Test
    @DisplayName("activeAt: Gamma Ltd owns well today (open-ended)")
    void activeAt_gammaOpenEnded() {
        try (Session session = driver.session()) {
            var result = session.run("""
                MATCH (w:Well {wellId: 'W-001'})-[r:OWNED_BY]->(c:Company {name: 'Gamma Ltd'})
                RETURN temporal.activeAt(r, '2025-01-01') AS active
                """).single();
            assertTrue(result.get("active").asBoolean());
        }
    }

    @Test
    @DisplayName("activeAt: Gamma Ltd did NOT own well before its effective_date")
    void activeAt_gammaBeforeStart() {
        try (Session session = driver.session()) {
            var result = session.run("""
                MATCH (w:Well {wellId: 'W-001'})-[r:OWNED_BY]->(c:Company {name: 'Gamma Ltd'})
                RETURN temporal.activeAt(r, '2022-01-01') AS active
                """).single();
            assertFalse(result.get("active").asBoolean());
        }
    }

    @Test
    @DisplayName("activeAt: relationship with no temporal properties is always active")
    void activeAt_noTemporalProps() {
        try (Session session = driver.session()) {
            var result = session.run("""
                MATCH (w:Well {wellId: 'W-001'})-[r:SUBJECT_TO]->(p:AdministrativeArea)
                RETURN temporal.activeAt(r, '2000-01-01') AS active
                """).single();
            assertTrue(result.get("active").asBoolean(),
                    "Relationship with no temporal props should always be active");
        }
    }

    @Test
    @DisplayName("activeAt: null relationship returns null")
    void activeAt_nullRelationship() {
        try (Session session = driver.session()) {
            var result = session.run(
                    "RETURN temporal.activeAt(null, '2024-01-01') AS active"
            ).single();
            assertTrue(result.get("active").isNull());
        }
    }

    // ── temporal.activeAt as WHERE filter ────────────────────────────────────

    @Test
    @DisplayName("activeAt in WHERE: exactly one owner in 2019")
    void whereFilter_oneOwnerIn2019() {
        try (Session session = driver.session()) {
            var results = session.run("""
                MATCH (w:Well {wellId: 'W-001'})-[r:OWNED_BY]->(c:Company)
                WHERE temporal.activeAt(r, '2019-01-01')
                RETURN c.name AS owner
                """).list();
            assertEquals(1, results.size());
            assertEquals("Alpha Corp", results.get(0).get("owner").asString());
        }
    }

    @Test
    @DisplayName("activeAt in WHERE: exactly one owner in 2021")
    void whereFilter_oneOwnerIn2021() {
        try (Session session = driver.session()) {
            var results = session.run("""
                MATCH (w:Well {wellId: 'W-001'})-[r:OWNED_BY]->(c:Company)
                WHERE temporal.activeAt(r, '2021-06-15')
                RETURN c.name AS owner
                """).list();
            assertEquals(1, results.size());
            assertEquals("Beta Inc", results.get(0).get("owner").asString());
        }
    }

    @Test
    @DisplayName("activeAt in WHERE: exactly one owner today")
    void whereFilter_oneOwnerToday() {
        try (Session session = driver.session()) {
            var results = session.run("""
                MATCH (w:Well {wellId: 'W-001'})-[r:OWNED_BY]->(c:Company)
                WHERE temporal.activeAt(r, '2025-03-01')
                RETURN c.name AS owner
                """).list();
            assertEquals(1, results.size());
            assertEquals("Gamma Ltd", results.get(0).get("owner").asString());
        }
    }

    @Test
    @DisplayName("activeAt in WHERE: no owner between ownership periods")
    void whereFilter_noOwnerInGap() {
        // There is no gap in this test data (they are contiguous), but test boundary
        // dates to verify the half-open interval is handled correctly
        try (Session session = driver.session()) {
            // Last day of Alpha's period
            var results = session.run("""
                MATCH (w:Well {wellId: 'W-001'})-[r:OWNED_BY]->(c:Company)
                WHERE temporal.activeAt(r, '2020-06-30')
                RETURN c.name AS owner
                """).list();
            assertEquals(1, results.size());
            assertEquals("Alpha Corp", results.get(0).get("owner").asString());

            // First day of Beta's period
            results = session.run("""
                MATCH (w:Well {wellId: 'W-001'})-[r:OWNED_BY]->(c:Company)
                WHERE temporal.activeAt(r, '2020-07-01')
                RETURN c.name AS owner
                """).list();
            assertEquals(1, results.size());
            assertEquals("Beta Inc", results.get(0).get("owner").asString());
        }
    }

    // ── temporal.asOf.relationships (procedure) ──────────────────────────────

    @Test
    @DisplayName("asOf.relationships: returns one active relationship at given date")
    void asOfRelationships_oneActive() {
        try (Session session = driver.session()) {
            var results = session.run("""
                MATCH (w:Well {wellId: 'W-001'})
                CALL temporal.asOf.relationships(w, 'OWNED_BY', '2021-03-01')
                YIELD rel, other, effectiveDate
                RETURN other.name AS owner, effectiveDate
                """).list();
            assertEquals(1, results.size());
            assertEquals("Beta Inc", results.get(0).get("owner").asString());
        }
    }

    @Test
    @DisplayName("asOf.relationships: returns all relationship types when * specified")
    void asOfRelationships_allTypes() {
        try (Session session = driver.session()) {
            // At any date: 1 OWNED_BY + 1 SUBJECT_TO = 2 active relationships
            var results = session.run("""
                MATCH (w:Well {wellId: 'W-001'})
                CALL temporal.asOf.relationships(w, '*', '2021-03-01')
                YIELD rel, other
                RETURN other.name AS connected
                """).list();
            assertEquals(2, results.size());
        }
    }

    // ── temporal.asOf.traverse (procedure) ───────────────────────────────────

    @Test
    @DisplayName("asOf.traverse: traverses only active relationships at given date")
    void asOfTraverse_activeOnly() {
        try (Session session = driver.session()) {
            var results = session.run("""
                MATCH (w:Well {wellId: 'W-001'})
                CALL temporal.asOf.traverse(w, 'OWNED_BY', '2019-06-01', 1)
                YIELD nodes, length
                RETURN [n IN nodes | n.name] AS path, length
                """).list();
            // Should reach Alpha Corp only
            assertTrue(results.stream().anyMatch(r ->
                    r.get("path").asList().contains("Alpha Corp")));
            assertTrue(results.stream().noneMatch(r ->
                    r.get("path").asList().contains("Beta Inc")));
        }
    }

    // ── temporal.changepoints (procedure) ────────────────────────────────────

    @Test
    @DisplayName("changepoints: returns 5 change events for 3 ownership periods")
    void changepoints_ownershipHistory() {
        try (Session session = driver.session()) {
            var results = session.run("""
                MATCH (w:Well {wellId: 'W-001'})
                CALL temporal.changepoints(w, 'OWNED_BY')
                YIELD changeDate, changeType, other
                RETURN changeDate, changeType, other.name AS company
                ORDER BY changeDate
                """).list();
            // 3 START events (one per ownership period) + 2 END events (Alpha + Beta)
            // Gamma has no end_date so only 1 START event
            assertEquals(5, results.size());

            // First event: Alpha starts
            assertEquals("START", results.get(0).get("changeType").asString());
            assertEquals("Alpha Corp", results.get(0).get("company").asString());
        }
    }

    // ── temporal.period (function) ───────────────────────────────────────────

    @Test
    @DisplayName("period: formats closed period correctly")
    void period_closedPeriod() {
        try (Session session = driver.session()) {
            var result = session.run("""
                MATCH (w:Well {wellId: 'W-001'})-[r:OWNED_BY]->(c:Company {name: 'Alpha Corp'})
                RETURN temporal.period(r) AS period
                """).single();
            String period = result.get("period").asString();
            assertTrue(period.contains("2018-01-01"), "Should contain start date");
            assertTrue(period.contains("2020-06-30"), "Should contain end date");
        }
    }

    @Test
    @DisplayName("period: formats open-ended period correctly")
    void period_openEnded() {
        try (Session session = driver.session()) {
            var result = session.run("""
                MATCH (w:Well {wellId: 'W-001'})-[r:OWNED_BY]->(c:Company {name: 'Gamma Ltd'})
                RETURN temporal.period(r) AS period
                """).single();
            String period = result.get("period").asString();
            assertTrue(period.contains("2023-01-01"), "Should contain start date");
            assertTrue(period.contains("present"), "Should say 'present' for open-ended");
        }
    }

    // ── temporal.overlaps (function) ─────────────────────────────────────────

    @Test
    @DisplayName("overlaps: Alpha active during its period")
    void overlaps_alphaActiveInRange() {
        try (Session session = driver.session()) {
            var result = session.run("""
                MATCH (w:Well {wellId: 'W-001'})-[r:OWNED_BY]->(c:Company {name: 'Alpha Corp'})
                RETURN temporal.overlaps(r, '2018-01-01', '2019-12-31') AS overlaps
                """).single();
            assertTrue(result.get("overlaps").asBoolean());
        }
    }

    @Test
    @DisplayName("overlaps: Alpha not active after its end_date")
    void overlaps_alphaNotActiveAfterEnd() {
        try (Session session = driver.session()) {
            var result = session.run("""
                MATCH (w:Well {wellId: 'W-001'})-[r:OWNED_BY]->(c:Company {name: 'Alpha Corp'})
                RETURN temporal.overlaps(r, '2021-01-01', '2021-12-31') AS overlaps
                """).single();
            assertFalse(result.get("overlaps").asBoolean());
        }
    }

    @Test
    @DisplayName("overlaps: returns all owners active during any part of 2020")
    void overlaps_multipleOwnersIn2020() {
        try (Session session = driver.session()) {
            // Both Alpha (ends June 30) and Beta (starts July 1) were active during 2020
            var results = session.run("""
                MATCH (w:Well {wellId: 'W-001'})-[r:OWNED_BY]->(c:Company)
                WHERE temporal.overlaps(r, '2020-01-01', '2020-12-31')
                RETURN c.name AS owner
                ORDER BY owner
                """).list();
            assertEquals(2, results.size());
            assertEquals("Alpha Corp", results.get(0).get("owner").asString());
            assertEquals("Beta Inc", results.get(1).get("owner").asString());
        }
    }
}
