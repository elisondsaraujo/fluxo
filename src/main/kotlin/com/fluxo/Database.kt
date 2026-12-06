package com.fluxo

import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * Acesso ao SQLite do Fluxo.
 *
 * Uma única conexão, com um lock global para serializar escritas
 * (o SQLite aceita um escritor por vez; o padrão do Vendi provou
 * que o custo é desprezível para uso individual).
 *
 * O banco fica em `./fluxo.db` por padrão; `DB_PATH` manda quando
 * definido (em produção, apontar para o volume persistente).
 * Migrações via `PRAGMA user_version` — hoje só existe a v1.
 */
class Banco(val caminho: String) {
    val conexao: Connection = DriverManager.getConnection("jdbc:sqlite:$caminho").also { conn ->
        conn.createStatement().use { it.execute("PRAGMA foreign_keys = ON") }
    }

    /** Lock global: toda operação no banco passa por aqui. */
    val trava = Any()

    init {
        migrar()
    }

    private fun migrar() {
        synchronized(trava) {
            val versao = conexao.createStatement().use { stmt ->
                stmt.executeQuery("PRAGMA user_version").use { rs ->
                    if (rs.next()) rs.getInt(1) else 0
                }
            }
            if (versao < 1) {
                conexao.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS quadros (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            nome TEXT NOT NULL,
                            cor TEXT NOT NULL DEFAULT '#0079bf',
                            created_at INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS colunas (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            quadro_id INTEGER NOT NULL REFERENCES quadros(id) ON DELETE CASCADE,
                            nome TEXT NOT NULL,
                            posicao INTEGER NOT NULL,
                            created_at INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_colunas_quadro ON colunas(quadro_id, posicao)"
                    )
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS cartoes (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            coluna_id INTEGER NOT NULL REFERENCES colunas(id) ON DELETE CASCADE,
                            titulo TEXT NOT NULL,
                            descricao TEXT NOT NULL DEFAULT '',
                            prioridade TEXT NOT NULL DEFAULT 'media'
                                CHECK (prioridade IN ('baixa', 'media', 'alta')),
                            data_limite TEXT,
                            posicao INTEGER NOT NULL,
                            created_at INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_cartoes_coluna ON cartoes(coluna_id, posicao)"
                    )
                    stmt.executeUpdate("PRAGMA user_version = 1")
                }
            }
        }
    }

    /** `SELECT 1` — usado pelo /health para provar que o banco abre. */
    fun ping(): Boolean = try {
        synchronized(trava) {
            conexao.createStatement().use { stmt ->
                stmt.executeQuery("SELECT 1").use { it.next() }
            }
        }
    } catch (_: Exception) {
        false
    }

    fun fechar() {
        runCatching { conexao.close() }
    }

    companion object {
        fun resolverCaminhoBanco(dbPathEnv: String?): String =
            dbPathEnv?.takeIf { it.isNotBlank() } ?: "fluxo.db"

        fun arquivoExiste(caminho: String): Boolean = File(caminho).exists()
    }
}
