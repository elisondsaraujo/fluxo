package com.fluxo

import java.io.File
import java.sql.Connection
import java.sql.DriverManager

enum class ModoBanco { SQLITE, POSTGRES }

/**
 * Configuração do banco. Dois modos, mesma API por cima:
 * - [Sqlite]: arquivo local (`./fluxo.db` por padrão) — desenvolvimento
 *   local e qualquer lugar com disco persistente.
 * - [Postgres]: banco externo via URL JDBC (Neon na Vercel, via
 *   `DATABASE_URL`) — obrigatório onde o disco é efêmero.
 */
sealed interface ConfigBanco {
    data class Sqlite(val caminho: String) : ConfigBanco
    data class Postgres(val jdbcUrl: String) : ConfigBanco
}

/**
 * Acesso ao banco do Fluxo.
 *
 * Uma única conexão, com um lock global para serializar escritas
 * (o SQLite aceita um escritor por vez; no Postgres o lock também
 * simplifica as renumerações de posição — o padrão do Vendi provou
 * que o custo é desprezível para uso individual).
 *
 * Migrações: SQLite usa `PRAGMA user_version` (v1); Postgres usa a
 * tabela `meta` (chave `versao`). O DDL é o mesmo modelo nos dois
 * dialetos — só muda a sintaxe de identidade/autoincremento.
 */
class Banco(val config: ConfigBanco) {
    val modo: ModoBanco = when (config) {
        is ConfigBanco.Sqlite -> ModoBanco.SQLITE
        is ConfigBanco.Postgres -> ModoBanco.POSTGRES
    }

    /** Caminho do arquivo SQLite; null no modo Postgres. */
    val caminho: String? = (config as? ConfigBanco.Sqlite)?.caminho

    val conexao: Connection = abrirConexao().also { conn ->
        // O Postgres já impõe chaves estrangeiras por padrão.
        if (modo == ModoBanco.SQLITE) {
            conn.createStatement().use { it.execute("PRAGMA foreign_keys = ON") }
        }
    }

    /** Lock global: toda operação no banco passa por aqui. */
    val trava = Any()

    init {
        migrar()
    }

    /** Atalho histórico: `Banco("fluxo.db")` é SQLite local. */
    constructor(caminho: String) : this(ConfigBanco.Sqlite(caminho))

    private fun abrirConexao(): Connection = when (val c = config) {
        is ConfigBanco.Sqlite -> DriverManager.getConnection("jdbc:sqlite:${c.caminho}")
        is ConfigBanco.Postgres -> DriverManager.getConnection(c.jdbcUrl)
    }

    private fun migrar() {
        when (modo) {
            ModoBanco.SQLITE -> migrarSqlite()
            ModoBanco.POSTGRES -> migrarPostgres()
        }
    }

    private fun migrarSqlite() {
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

    private fun migrarPostgres() {
        synchronized(trava) {
            // A tabela meta existe antes da leitura da versão, para o
            // primeiro boot criar tudo na ordem certa.
            conexao.createStatement().use { stmt ->
                stmt.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS meta (
                        chave TEXT PRIMARY KEY,
                        valor TEXT NOT NULL
                    )
                    """.trimIndent()
                )
            }
            if (lerVersaoPostgres() < 1) {
                conexao.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS quadros (
                            id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                            nome TEXT NOT NULL,
                            cor TEXT NOT NULL DEFAULT '#0079bf',
                            created_at BIGINT NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS colunas (
                            id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                            quadro_id BIGINT NOT NULL REFERENCES quadros(id) ON DELETE CASCADE,
                            nome TEXT NOT NULL,
                            posicao INTEGER NOT NULL,
                            created_at BIGINT NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_colunas_quadro ON colunas(quadro_id, posicao)"
                    )
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS cartoes (
                            id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                            coluna_id BIGINT NOT NULL REFERENCES colunas(id) ON DELETE CASCADE,
                            titulo TEXT NOT NULL,
                            descricao TEXT NOT NULL DEFAULT '',
                            prioridade TEXT NOT NULL DEFAULT 'media'
                                CHECK (prioridade IN ('baixa', 'media', 'alta')),
                            data_limite TEXT,
                            posicao INTEGER NOT NULL,
                            created_at BIGINT NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_cartoes_coluna ON cartoes(coluna_id, posicao)"
                    )
                    // Duas instâncias subindo juntas (a Vercel escala)
                    // podem tentar gravar a versão ao mesmo tempo: a
                    // segunda esbarra na chave primária (23505) e segue.
                    try {
                        stmt.executeUpdate(
                            "INSERT INTO meta (chave, valor) VALUES ('versao', '1')"
                        )
                    } catch (e: java.sql.SQLException) {
                        if (e.sqlState != "23505") throw e
                    }
                }
            }
        }
    }

    private fun lerVersaoPostgres(): Int {
        conexao.createStatement().use { stmt ->
            stmt.executeQuery("SELECT valor FROM meta WHERE chave = 'versao'").use { rs ->
                return if (rs.next()) rs.getString(1).toIntOrNull() ?: 0 else 0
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

    /** Descrição segura para log — nunca inclui a URL (tem senha). */
    fun descricao(): String = when (modo) {
        ModoBanco.SQLITE -> "sqlite:${caminho ?: "fluxo.db"}"
        ModoBanco.POSTGRES -> "postgres (DATABASE_URL)"
    }

    companion object {
        fun resolverCaminhoBanco(dbPathEnv: String?): String =
            dbPathEnv?.takeIf { it.isNotBlank() } ?: "fluxo.db"

        fun arquivoExiste(caminho: String): Boolean = File(caminho).exists()

        /**
         * Converte `DATABASE_URL` para URL JDBC, ou null quando ausente.
         * Aceita `postgres://...` (formato do Neon/Vercel) e qualquer
         * URL `jdbc:...` (útil para testes locais com H2). Qualquer
         * outro valor é erro de configuração — falhar no boot é melhor
         * do que cair silenciosamente para o SQLite efêmero.
         *
         * A URL com pool do Neon passa por PgBouncer em modo transação,
         * que não aceita prepared statements nomeados; desligar o
         * cache deles (`prepareThreshold=0`) evita erros no meio das
         * transações. Sem custo relevante para este volume de uso.
         */
        fun converterDatabaseUrl(databaseUrl: String?): String? {
            val bruto = databaseUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val base = when {
                bruto.startsWith("postgres://") ->
                    "jdbc:postgresql://" + bruto.removePrefix("postgres://")
                bruto.startsWith("postgresql://") ->
                    "jdbc:postgresql://" + bruto.removePrefix("postgresql://")
                bruto.startsWith("jdbc:postgresql://") -> bruto
                bruto.startsWith("jdbc:") -> return bruto
                else -> throw IllegalArgumentException(
                    "DATABASE_URL inválida: esperado postgres:// ou jdbc:postgresql://"
                )
            }
            return if (base.contains("prepareThreshold=")) base
            else base + if (base.contains("?")) "&prepareThreshold=0" else "?prepareThreshold=0"
        }

        fun postgres(jdbcUrl: String): Banco = Banco(ConfigBanco.Postgres(jdbcUrl))

        /**
         * Seleção por ambiente: `DATABASE_URL` manda (Postgres);
         * sem ela, SQLite local via `DB_PATH` (padrão `fluxo.db`).
         */
        fun criar(): Banco {
            val url = converterDatabaseUrl(System.getenv("DATABASE_URL"))
            return if (url != null) postgres(url)
            else Banco(resolverCaminhoBanco(System.getenv("DB_PATH")))
        }
    }
}
