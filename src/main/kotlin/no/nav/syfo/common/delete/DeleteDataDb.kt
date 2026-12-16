package no.nav.syfo.common.delete

import no.nav.syfo.application.database.DatabaseInterface
import java.sql.Connection
import java.sql.Date
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class DeleteDataDb(
    private val database: DatabaseInterface,
) {
    fun deleteOldData(
        date: LocalDate,
        cutoff: Instant,
    ): DeleteResult =
        database.connection.use { connection ->
            val result =
                DeleteResult(
                    deletedSykmeldt = deleteSykmeldt(connection, date),
                    deletedSykmelding = deleteSykmelding(connection, date),
                    deletedSoknader = deleteSoknader(connection, date),
                    deletedHendelser = deleteExpiredHendelser(connection, cutoff),
                )
            connection.commit()
            result
        }

    private fun deleteSoknader(
        connection: Connection,
        date: LocalDate,
    ): Int =
        connection
            .prepareStatement(
                """
            delete from soknad where tom < ?;
        """,
            ).use { ps ->
                ps.setDate(1, Date.valueOf(date))
                ps.executeUpdate()
            }

    private fun deleteSykmelding(
        connection: Connection,
        date: LocalDate,
    ): Int =
        connection
            .prepareStatement(
                """
            delete from sykmelding where latest_tom < ?;
        """,
            ).use { ps ->
                ps.setDate(1, Date.valueOf(date))
                ps.executeUpdate()
            }

    private fun deleteSykmeldt(
        connection: Connection,
        date: LocalDate,
    ): Int =
        connection
            .prepareStatement(
                """
            delete from sykmeldt where latest_tom < ?;
        """,
            ).use { ps ->
                ps.setDate(1, Date.valueOf(date))
                ps.executeUpdate()
            }

    private fun deleteExpiredHendelser(
        connection: Connection,
        cutoff: Instant,
    ): Int =
        connection
            .prepareStatement(
                """
            delete from hendelser where utlopstidspunkt < ?;
        """,
            ).use { ps ->
                ps.setTimestamp(1, Timestamp.from(cutoff))
                ps.executeUpdate()
            }

    fun hendelserWithoutExactMatch(cutoff: Instant): Map<String, List<UUID>> =
        database.connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT h.pasient_fnr, h.hendelse_id FROM hendelser h
                    WHERE (h.utlopstidspunkt IS NULL OR h.utlopstidspunkt >= ?)
                      AND NOT EXISTS (SELECT 1 FROM sykmeldt s WHERE s.pasient_fnr = h.pasient_fnr)
                    """,
                ).use { ps ->
                    ps.setTimestamp(1, Timestamp.from(cutoff))
                    ps.executeQuery().use { rows ->
                        val candidates = mutableMapOf<String, MutableList<UUID>>()
                        while (rows.next()) {
                            val ident = rows.getString("pasient_fnr")
                            val id = rows.getObject("hendelse_id", UUID::class.java)
                            candidates.getOrPut(ident) { mutableListOf() }.add(id)
                        }
                        candidates
                    }
                }
        }

    fun deleteUnmatchedHendelser(
        candidates: Map<String, List<UUID>>,
        confirmed: Map<String, Set<String>>,
    ): Int =
        database.connection.use { connection ->
            val deleted =
                connection
                    .prepareStatement(
                        """
                        DELETE FROM hendelser
                        WHERE pasient_fnr = ? AND hendelse_id = ANY(?)
                          AND NOT EXISTS (SELECT 1 FROM sykmeldt WHERE pasient_fnr = ANY(?))
                        """,
                    ).use { ps ->
                        confirmed.entries.sumOf { (ident, identer) ->
                            require(ident in identer)
                            val ids = candidates.getValue(ident).toTypedArray()
                            ps.setString(1, ident)
                            ps.setArray(2, connection.createArrayOf("uuid", ids))
                            ps.setArray(3, connection.createArrayOf("text", identer.toTypedArray()))
                            ps.executeUpdate()
                        }
                    }
            connection.commit()
            deleted
        }
}
