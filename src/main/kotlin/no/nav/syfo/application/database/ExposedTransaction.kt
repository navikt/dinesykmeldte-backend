package no.nav.syfo.application.database

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import java.sql.Connection
import org.jetbrains.exposed.v1.jdbc.Database as ExposedDatabase

fun connectExposed(database: Database): ExposedDatabase =
    ExposedDatabase.connect(
        datasource = database.dataSource,
        databaseConfig =
            DatabaseConfig {
                defaultIsolationLevel = Connection.TRANSACTION_READ_COMMITTED
            },
    )

suspend fun <T> ExposedDatabase.transaction(
    transactionIsolation: Int = Connection.TRANSACTION_READ_COMMITTED,
    block: suspend JdbcTransaction.() -> T,
): T =
    withContext(Dispatchers.IO) {
        suspendTransaction(this@transaction, transactionIsolation) { block() }
    }
