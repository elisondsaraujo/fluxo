package com.fluxo

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties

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
    data class Postgres(
        val jdbcUrl: String,
        val usuario: String? = null,
        val senha: String? = null
    ) : ConfigBanco
}

/**
 * Falha de conexão com o banco no meio de uma operação/transação.
 * É um erro CONTROLADO: a rota responde 503 com mensagem genérica em
 * pt-BR (ver StatusPages), sem vazar detalhe do driver, e a próxima
 * operação reabre a conexão sozinha.
 */
class BancoIndisponivelException(causa: Throwable? = null) :
    RuntimeException("banco temporariamente indisponível", causa)

/**
 * Acesso ao banco do Fluxo.
 *
 * Uma única conexão por vez, com um lock global para serializar escritas
 * (o SQLite aceita um escritor por vez; no Postgres o lock também
 * simplifica as renumerações de posição — o padrão do Vendi provou
 * que o custo é desprezível para uso individual). Quando a conexão
 * morre (o Neon gratuito pausa o compute, a rede cai), ela é reaberta
 * sob demanda — ver [conexaoAtiva].
 *
 * Migrações: SQLite usa `PRAGMA user_version` (v9); Postgres usa a
 * tabela `meta` (chave `versao`). O DDL é o mesmo modelo nos dois
 * dialetos — só muda a sintaxe de identidade/autoincremento.
 * v2 adiciona a flag `arquivado` em quadros (arquivamento sem apagar).
 * v3 cria `subtarefas`, `comentarios` e `anexos` (checklist, comentários e anexos do cartão).
 * v4 cria `usuarios`, `sessoes` e `codigos_verificacao` (login com
 * e-mail+senha e Google) e adiciona `usuario_id` em quadros — os
 * quadros antigos ficam com NULL e só são adotados quando existe um
 * único usuário no sistema (ver [RepositorioAuth.adotarOrfaos]).
 * v5 cria `oauth_states` (state anti-CSRF do Google no banco, só o
 * hash SHA-256 — sem ele o callback falha quando o /google e o
 * callback caem em instâncias diferentes, como na Vercel).
 * v6 cria `tentativas_login` (bloqueio progressivo de login, DB-backed
 * para valer entre instâncias) e adiciona `salt` em
 * `codigos_verificacao` (o hash do código passa a ser
 * SHA-256(salt + codigo) — sem salt, 900 mil valores possíveis
 * permitem reverter qualquer código vivo offline num vazamento do
 * banco). Linhas antigas ficam com salt NULL e continuam válidas
 * pelo hash sem salt até expirarem (no máximo 10 min).
 * v7 cria `limites_rate` (contadores do rate limit, DB-backed para
 * valer entre instâncias — o mapa em memória antigo
 * zerava no restart e não valia entre containers; ver [LimitadorRate]).
 * v8 adiciona o estado do cartão em `cartoes` (`sinalizado`,
 * `concluido` e `arquivado`).
 * v9 adiciona o registro datado do aceite dos Termos/Privacidade em
 * `usuarios` (`aceite_termos_em`, em milissegundos, e
 * `aceite_termos_versao`). Contas anteriores à v9 ficam com NULL nos
 * dois campos: não há data retroativa inventada para um aceite que
 * não foi registrado quando aconteceu.
 */
class Banco(val config: ConfigBanco) {
    val modo: ModoBanco = when (config) {
        is ConfigBanco.Sqlite -> ModoBanco.SQLITE
        is ConfigBanco.Postgres -> ModoBanco.POSTGRES
    }

    /** Caminho do arquivo SQLite; null no modo Postgres. */
    val caminho: String? = (config as? ConfigBanco.Sqlite)?.caminho

    /**
     * Conexão atual com o banco. O Neon gratuito pausa o compute após
     * ~5 min sem uso e o socket morre; uma conexão aberta só na
     * inicialização e nunca revalidada deixava o /health em 503 até o
     * app reiniciar. Por isso a conexão vive num campo privado e é
     * exposta por um acessor que reabre sozinha quando a atual está
     * fechada ou inválida — todo uso passa por ele (repositórios,
     * rate limit, /health). Continua sendo uma única conexão por vez.
     */
    private var conexaoInterna: Connection = novaConexao()

    /**
     * Última validação (`isValid`) bem-sucedida. Validar a cada acesso
     * a [conexao] custava uma ida e volta ao Neon por comando JDBC
     * (dezenas por requisição); agora a validação é amortizada: no
     * máximo uma a cada [INTERVALO_VALIDACAO_MS]. O cenário que
     * importa — Neon pausado após ~5 min ocioso — continua coberto:
     * depois de ocioso, a primeira requisição valida e reabre. Se a
     * conexão morrer no meio do tráfego, a recuperação acontece em
     * até um intervalo (e transações que caem viram 503 controlado,
     * ver [transacao]).
     */
    @Volatile
    private var ultimaValidacaoMs: Long = System.currentTimeMillis()

    /** Profundidade de transação aberta nesta instância (sob [trava]). */
    private var profundidadeTransacao = 0

    /** Conexão viva: reabre sozinha quando a atual morreu. */
    val conexao: Connection
        get() = conexaoAtiva()

    /**
     * Devolve uma conexão viva, reabrindo quando a atual está fechada
     * ou não responde ao `isValid` (amortizado, ver
     * [ultimaValidacaoMs]). Roda sob [trava] (o acessor sincroniza;
     * quem já a detém — repositórios, `ping`, migrações — reentra sem
     * travar). Durante uma transação aberta NUNCA reabre: trocar a
     * conexão no meio faria o `commit()` cair numa conexão nova em
     * autocommit (exceção) e perderia o trabalho já feito na antiga —
     * quem trata a queda é [transacao]. Se a reabertura falhar (banco
     * realmente fora), a exceção sobe para o chamador: o /health
     * continua devolvendo 503 nesse caso e volta a 200 sozinho quando
     * o banco volta, sem precisar reiniciar o app.
     */
    private fun conexaoAtiva(): Connection {
        synchronized(trava) {
            val atual = conexaoInterna
            if (profundidadeTransacao > 0) return atual
            val agora = System.currentTimeMillis()
            val fechada = runCatching { atual.isClosed }.getOrDefault(true)
            if (!fechada && agora - ultimaValidacaoMs < INTERVALO_VALIDACAO_MS) {
                return atual
            }
            val viva = !fechada &&
                runCatching { atual.isValid(2) }.getOrDefault(false)
            if (viva) {
                ultimaValidacaoMs = agora
                return atual
            }
            runCatching { atual.close() }
            conexaoInterna = novaConexao()
            ultimaValidacaoMs = System.currentTimeMillis()
            return conexaoInterna
        }
    }

    /**
     * Transação única do app (repositórios delegam para cá): roda
     * [bloco] com autocommit desligado na MESMA conexão do início ao
     * fim. Transações aninhadas participam da externa (só a mais
     * externa faz commit/rollback). Se a conexão cair no meio, faz
     * rollback best-effort, descarta a conexão morta (a próxima
     * operação reabre) e lança [BancoIndisponivelException] — erro
     * controlado (503), nunca um commit numa conexão nova.
     */
    fun <T> transacao(bloco: () -> T): T {
        synchronized(trava) {
            if (profundidadeTransacao > 0) {
                profundidadeTransacao++
                try {
                    return bloco()
                } finally {
                    profundidadeTransacao--
                }
            }
            val conn = conexaoAtiva()
            val autoCommitAntes = runCatching { conn.autoCommit }.getOrDefault(true)
            profundidadeTransacao = 1
            try {
                conn.autoCommit = false
                val resultado = bloco()
                conn.commit()
                return resultado
            } catch (e: Exception) {
                runCatching { conn.rollback() }
                if (ehFalhaDeConexao(e, conn)) {
                    // Descarta a conexão morta: o próximo acesso reabre.
                    runCatching { conn.close() }
                    ultimaValidacaoMs = 0
                    throw BancoIndisponivelException(e)
                }
                throw e
            } finally {
                profundidadeTransacao = 0
                runCatching { conn.autoCommit = autoCommitAntes }
            }
        }
    }

    /** True quando a exceção indica conexão caída (não erro de SQL comum). */
    private fun ehFalhaDeConexao(e: Exception, conn: Connection): Boolean {
        if (runCatching { conn.isClosed }.getOrDefault(true)) return true
        var causa: Throwable? = e
        while (causa != null) {
            if (causa is java.sql.SQLException) {
                val estado = causa.sqlState
                // Classe 08 = connection exception (Postgres/H2).
                if (estado != null && estado.startsWith("08")) return true
                val msg = causa.message?.lowercase().orEmpty()
                if ("connection" in msg && ("closed" in msg || "terminated" in msg || "reset" in msg)) {
                    return true
                }
            }
            causa = causa.cause
        }
        return false
    }

    /** Abre uma conexão nova e aplica a configuração inicial. */
    private fun novaConexao(): Connection = abrirConexao().also { conn ->
        // O Postgres já impõe chaves estrangeiras por padrão.
        if (modo == ModoBanco.SQLITE) {
            conn.createStatement().use { stmt ->
                stmt.execute("PRAGMA foreign_keys = ON")
                // Escritores concorrentes (outra instância/processo no
                // mesmo arquivo) esperam em vez de falhar na hora com
                // "database is locked" — o upsert do rate limit e as
                // transações dependem disso para não virar 500.
                stmt.execute("PRAGMA busy_timeout = 5000")
            }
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
        is ConfigBanco.Postgres -> {
            val props = Properties()
            c.usuario?.let { props.setProperty("user", it) }
            c.senha?.let { props.setProperty("password", it) }
            DriverManager.getConnection(c.jdbcUrl, props)
        }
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
                            arquivado INTEGER NOT NULL DEFAULT 0,
                            usuario_id INTEGER,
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
                    stmt.executeUpdate("PRAGMA user_version = 2")
                }
            }
            if (versao < 2) {
                // Bancos v1: adiciona a flag de arquivamento sem tocar
                // nos dados. O `PRAGMA table_info` protege o caso do
                // banco novo, que já nasce com a coluna (v1 + v2 juntas).
                conexao.createStatement().use { stmt ->
                    val temColuna = stmt.executeQuery("PRAGMA table_info(quadros)").use { rs ->
                        var achou = false
                        while (rs.next()) {
                            if (rs.getString("name") == "arquivado") achou = true
                        }
                        achou
                    }
                    if (!temColuna) {
                        stmt.executeUpdate(
                            "ALTER TABLE quadros ADD COLUMN arquivado INTEGER NOT NULL DEFAULT 0"
                        )
                    }
                    stmt.executeUpdate("PRAGMA user_version = 2")
                }
            }
            if (versao < 3) {
                conexao.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS subtarefas (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            cartao_id INTEGER NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE,
                            titulo TEXT NOT NULL,
                            concluida INTEGER NOT NULL DEFAULT 0,
                            posicao INTEGER NOT NULL,
                            created_at INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_subtarefas_cartao ON subtarefas(cartao_id, posicao)"
                    )
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS comentarios (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            cartao_id INTEGER NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE,
                            texto TEXT NOT NULL,
                            created_at INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_comentarios_cartao ON comentarios(cartao_id, created_at)"
                    )
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS anexos (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            cartao_id INTEGER NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE,
                            nome TEXT NOT NULL,
                            tipo_mime TEXT NOT NULL DEFAULT 'application/octet-stream',
                            tamanho INTEGER NOT NULL,
                            conteudo BLOB NOT NULL,
                            created_at INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_anexos_cartao ON anexos(cartao_id, created_at)"
                    )
                    stmt.executeUpdate("PRAGMA user_version = 3")
                }
            }
            if (versao < 4) {
                conexao.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS usuarios (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            email TEXT NOT NULL UNIQUE,
                            nome TEXT,
                            senha_hash TEXT,
                            provider TEXT NOT NULL DEFAULT 'email'
                                CHECK (provider IN ('email', 'google')),
                            provider_id TEXT,
                            email_verificado INTEGER NOT NULL DEFAULT 0,
                            created_at INTEGER NOT NULL,
                            UNIQUE(provider, provider_id)
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS sessoes (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            usuario_id INTEGER NOT NULL REFERENCES usuarios(id) ON DELETE CASCADE,
                            token_hash TEXT NOT NULL UNIQUE,
                            created_at INTEGER NOT NULL,
                            expira_em INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_sessoes_token ON sessoes(token_hash)"
                    )
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS codigos_verificacao (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            email TEXT NOT NULL,
                            codigo_hash TEXT NOT NULL,
                            salt TEXT,
                            tentativas INTEGER NOT NULL DEFAULT 0,
                            created_at INTEGER NOT NULL,
                            expira_em INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_codigos_email ON codigos_verificacao(email)"
                    )
                    // Bancos v3: adiciona o dono dos quadros sem tocar
                    // nos dados. O `PRAGMA table_info` protege o caso do
                    // banco novo, que já nasce com a coluna (v1 + v4 juntas).
                    // Sem FK na coluna: o Postgres não aceita REFERENCES
                    // para uma tabela criada depois no mesmo DDL, e os dois
                    // dialetos ficam iguais — a posse é imposta pela
                    // aplicação (ver Repositorio.quadroPertenceA).
                    val temColuna = stmt.executeQuery("PRAGMA table_info(quadros)").use { rs ->
                        var achou = false
                        while (rs.next()) {
                            if (rs.getString("name") == "usuario_id") achou = true
                        }
                        achou
                    }
                    if (!temColuna) {
                        stmt.executeUpdate(
                            "ALTER TABLE quadros ADD COLUMN usuario_id INTEGER"
                        )
                    }
                    stmt.executeUpdate("PRAGMA user_version = 4")
                }
            }
            if (versao < 5) {
                conexao.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS oauth_states (
                            state_hash TEXT PRIMARY KEY,
                            criado_em INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate("PRAGMA user_version = 5")
                }
            }
            if (versao < 6) {
                conexao.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS tentativas_login (
                            email_hash TEXT PRIMARY KEY,
                            falhas INTEGER NOT NULL DEFAULT 0,
                            bloqueado_ate INTEGER NOT NULL DEFAULT 0,
                            atualizado_em INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    // Bancos v5: adiciona o salt do código. O PRAGMA
                    // protege o caso do banco novo, que já nasce com a
                    // coluna (v4 + v6 juntas) — ver o CREATE TABLE de
                    // codigos_verificacao acima. Linhas antigas ficam
                    // com salt NULL (fallback sem salt até expirarem).
                    val temSalt = stmt.executeQuery("PRAGMA table_info(codigos_verificacao)").use { rs ->
                        var achou = false
                        while (rs.next()) {
                            if (rs.getString("name") == "salt") achou = true
                        }
                        achou
                    }
                    if (!temSalt) {
                        stmt.executeUpdate(
                            "ALTER TABLE codigos_verificacao ADD COLUMN salt TEXT"
                        )
                    }
                    stmt.executeUpdate("PRAGMA user_version = 6")
                }
            }
            if (versao < 7) {
                conexao.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS limites_rate (
                            chave TEXT PRIMARY KEY,
                            contador INTEGER NOT NULL,
                            inicio_ms INTEGER NOT NULL,
                            janela_ms INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate("PRAGMA user_version = 7")
                }
            }
            if (versao < 8) {
                // Fase 1: estado do cartão (Kan Do) — sinalizar,
                // concluir e arquivar. Bancos antigos ganham as três
                // colunas sem tocar nos dados; o `PRAGMA table_info`
                // protege o caso de a coluna já existir. Bancos novos
                // passam por aqui também (a versão lida no início é 0)
                // e ganham as colunas no mesmo boot. Cartões antigos
                // nascem com os três estados desligados (0).
                conexao.createStatement().use { stmt ->
                    for (coluna in listOf("sinalizado", "concluido", "arquivado")) {
                        val temColuna = stmt.executeQuery("PRAGMA table_info(cartoes)").use { rs ->
                            var achou = false
                            while (rs.next()) {
                                if (rs.getString("name") == coluna) achou = true
                            }
                            achou
                        }
                        if (!temColuna) {
                            stmt.executeUpdate(
                                "ALTER TABLE cartoes ADD COLUMN $coluna INTEGER NOT NULL DEFAULT 0"
                            )
                        }
                    }
                    stmt.executeUpdate("PRAGMA user_version = 8")
                }
            }
            if (versao < 9) {
                // Registro datado do aceite dos Termos/Privacidade.
                // As colunas são anuláveis de propósito: contas que já
                // existiam antes desta migração ficam com NULL, sem
                // data retroativa inventada. O `PRAGMA table_info`
                // protege uma reaplicação parcial; a captura de
                // "duplicate column" cobre dois processos migrando o
                // mesmo arquivo ao mesmo tempo.
                conexao.createStatement().use { stmt ->
                    for ((coluna, tipo) in listOf(
                        "aceite_termos_em" to "INTEGER",
                        "aceite_termos_versao" to "TEXT"
                    )) {
                        val temColuna = stmt.executeQuery("PRAGMA table_info(usuarios)").use { rs ->
                            var achou = false
                            while (rs.next()) {
                                if (rs.getString("name") == coluna) achou = true
                            }
                            achou
                        }
                        if (!temColuna) {
                            try {
                                stmt.executeUpdate(
                                    "ALTER TABLE usuarios ADD COLUMN $coluna $tipo"
                                )
                            } catch (e: java.sql.SQLException) {
                                if (e.message?.contains("duplicate column", ignoreCase = true) != true) {
                                    throw e
                                }
                            }
                        }
                    }
                    stmt.executeUpdate("PRAGMA user_version = 9")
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
                            arquivado INTEGER NOT NULL DEFAULT 0,
                            usuario_id BIGINT,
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
                            "INSERT INTO meta (chave, valor) VALUES ('versao', '2')"
                        )
                    } catch (e: java.sql.SQLException) {
                        if (e.sqlState != "23505") throw e
                    }
                }
            }
            if (lerVersaoPostgres() < 2) {
                // Bancos v1: adiciona a flag de arquivamento sem tocar
                // nos dados. O `information_schema` protege o caso do
                // banco novo, que já nasce com a coluna (v1 + v2 juntas).
                conexao.createStatement().use { stmt ->
                    val temColuna = stmt.executeQuery(
                        "SELECT 1 FROM information_schema.columns " +
                            "WHERE table_name = 'quadros' AND column_name = 'arquivado'"
                    ).use { rs -> rs.next() }
                    if (!temColuna) {
                        stmt.executeUpdate(
                            "ALTER TABLE quadros ADD COLUMN arquivado INTEGER NOT NULL DEFAULT 0"
                        )
                    }
                    stmt.executeUpdate(
                        "UPDATE meta SET valor = '2' WHERE chave = 'versao'"
                    )
                }
            }
            if (lerVersaoPostgres() < 3) {
                conexao.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS subtarefas (
                            id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                            cartao_id BIGINT NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE,
                            titulo TEXT NOT NULL,
                            concluida INTEGER NOT NULL DEFAULT 0,
                            posicao INTEGER NOT NULL,
                            created_at BIGINT NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_subtarefas_cartao ON subtarefas(cartao_id, posicao)"
                    )
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS comentarios (
                            id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                            cartao_id BIGINT NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE,
                            texto TEXT NOT NULL,
                            created_at BIGINT NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_comentarios_cartao ON comentarios(cartao_id, created_at)"
                    )
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS anexos (
                            id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                            cartao_id BIGINT NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE,
                            nome TEXT NOT NULL,
                            tipo_mime TEXT NOT NULL DEFAULT 'application/octet-stream',
                            tamanho BIGINT NOT NULL,
                            conteudo BYTEA NOT NULL,
                            created_at BIGINT NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_anexos_cartao ON anexos(cartao_id, created_at)"
                    )
                    // A linha 'versao' já existe (v1); se duas instâncias
                    // subirem juntas, a segunda vê 0 linhas no UPDATE e
                    // esbarra na chave primária do INSERT (23505).
                    val atualizados = stmt.executeUpdate(
                        "UPDATE meta SET valor = '3' WHERE chave = 'versao'"
                    )
                    if (atualizados == 0) {
                        try {
                            stmt.executeUpdate(
                                "INSERT INTO meta (chave, valor) VALUES ('versao', '3')"
                            )
                        } catch (e: java.sql.SQLException) {
                            if (e.sqlState != "23505") throw e
                        }
                    }
                }
            }
            if (lerVersaoPostgres() < 4) {
                conexao.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS usuarios (
                            id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                            email TEXT NOT NULL UNIQUE,
                            nome TEXT,
                            senha_hash TEXT,
                            provider TEXT NOT NULL DEFAULT 'email'
                                CHECK (provider IN ('email', 'google')),
                            provider_id TEXT,
                            email_verificado INTEGER NOT NULL DEFAULT 0,
                            created_at BIGINT NOT NULL,
                            UNIQUE(provider, provider_id)
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS sessoes (
                            id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                            usuario_id BIGINT NOT NULL REFERENCES usuarios(id) ON DELETE CASCADE,
                            token_hash TEXT NOT NULL UNIQUE,
                            created_at BIGINT NOT NULL,
                            expira_em BIGINT NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_sessoes_token ON sessoes(token_hash)"
                    )
                    stmt.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS codigos_verificacao (
                            id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                            email TEXT NOT NULL,
                            codigo_hash TEXT NOT NULL,
                            salt TEXT,
                            tentativas INTEGER NOT NULL DEFAULT 0,
                            created_at BIGINT NOT NULL,
                            expira_em BIGINT NOT NULL
                        )
                        """.trimIndent()
                    )
                    stmt.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_codigos_email ON codigos_verificacao(email)"
                    )
                    // Bancos v3: adiciona o dono dos quadros sem tocar
                    // nos dados (o banco novo já nasce com a coluna).
                    val temColuna = stmt.executeQuery(
                        "SELECT 1 FROM information_schema.columns " +
                            "WHERE table_name = 'quadros' AND column_name = 'usuario_id'"
                    ).use { rs -> rs.next() }
                    if (!temColuna) {
                        stmt.executeUpdate(
                            "ALTER TABLE quadros ADD COLUMN usuario_id BIGINT"
                        )
                    }
                    val atualizados4 = stmt.executeUpdate(
                        "UPDATE meta SET valor = '4' WHERE chave = 'versao'"
                    )
                    if (atualizados4 == 0) {
                        try {
                            stmt.executeUpdate(
                                "INSERT INTO meta (chave, valor) VALUES ('versao', '4')"
                            )
                        } catch (e: java.sql.SQLException) {
                            if (e.sqlState != "23505") throw e
                        }
                    }
                }
            }
            if (lerVersaoPostgres() < 5) {
                conexao.createStatement().use { stmt ->
                    // Dois containers podem migrar ao mesmo tempo (deploy
                    // na Vercel): o CREATE TABLE IF NOT EXISTS não é
                    // atômico sob concorrência — os dois veem a tabela
                    // ausente e os dois tentam criar; o segundo morre com
                    // unique_violation em pg_type (23505), não com
                    // duplicate_table (42P07). Engolir só esses dois
                    // erros: a tabela já existe, criada pelo outro
                    // container, e a migração segue (o UPDATE do meta
                    // abaixo é idempotente). Qualquer outro erro explode
                    // como antes. Visto em produção em 2026-12-07.
                    try {
                        stmt.executeUpdate(
                            """
                            CREATE TABLE IF NOT EXISTS oauth_states (
                                state_hash TEXT PRIMARY KEY,
                                criado_em BIGINT NOT NULL
                            )
                            """.trimIndent()
                        )
                    } catch (e: java.sql.SQLException) {
                        if (e.sqlState != "23505" && e.sqlState != "42P07") throw e
                    }
                    val atualizados5 = stmt.executeUpdate(
                        "UPDATE meta SET valor = '5' WHERE chave = 'versao'"
                    )
                    if (atualizados5 == 0) {
                        try {
                            stmt.executeUpdate(
                                "INSERT INTO meta (chave, valor) VALUES ('versao', '5')"
                            )
                        } catch (e: java.sql.SQLException) {
                            if (e.sqlState != "23505") throw e
                        }
                    }
                }
            }
            if (lerVersaoPostgres() < 6) {
                conexao.createStatement().use { stmt ->
                    // Mesmo padrão anti-corrida da v5: dois containers
                    // podem tentar criar a tabela ao mesmo tempo.
                    try {
                        stmt.executeUpdate(
                            """
                            CREATE TABLE IF NOT EXISTS tentativas_login (
                                email_hash TEXT PRIMARY KEY,
                                falhas INTEGER NOT NULL DEFAULT 0,
                                bloqueado_ate BIGINT NOT NULL DEFAULT 0,
                                atualizado_em BIGINT NOT NULL
                            )
                            """.trimIndent()
                        )
                    } catch (e: java.sql.SQLException) {
                        if (e.sqlState != "23505" && e.sqlState != "42P07") throw e
                    }
                    // Bancos v5: adiciona o salt do código (o banco novo
                    // já nasce com a coluna no CREATE TABLE da v4).
                    val temSalt = stmt.executeQuery(
                        "SELECT 1 FROM information_schema.columns " +
                            "WHERE table_name = 'codigos_verificacao' AND column_name = 'salt'"
                    ).use { rs -> rs.next() }
                    if (!temSalt) {
                        stmt.executeUpdate(
                            "ALTER TABLE codigos_verificacao ADD COLUMN salt TEXT"
                        )
                    }
                    val atualizados6 = stmt.executeUpdate(
                        "UPDATE meta SET valor = '6' WHERE chave = 'versao'"
                    )
                    if (atualizados6 == 0) {
                        try {
                            stmt.executeUpdate(
                                "INSERT INTO meta (chave, valor) VALUES ('versao', '6')"
                            )
                        } catch (e: java.sql.SQLException) {
                            if (e.sqlState != "23505") throw e
                        }
                    }
                }
            }
            if (lerVersaoPostgres() < 7) {
                conexao.createStatement().use { stmt ->
                    // Mesmo padrão anti-corrida da v5/v6: dois containers
                    // podem tentar criar a tabela ao mesmo tempo.
                    try {
                        stmt.executeUpdate(
                            """
                            CREATE TABLE IF NOT EXISTS limites_rate (
                                chave TEXT PRIMARY KEY,
                                contador INTEGER NOT NULL,
                                inicio_ms BIGINT NOT NULL,
                                janela_ms BIGINT NOT NULL
                            )
                            """.trimIndent()
                        )
                    } catch (e: java.sql.SQLException) {
                        if (e.sqlState != "23505" && e.sqlState != "42P07") throw e
                    }
                    val atualizados7 = stmt.executeUpdate(
                        "UPDATE meta SET valor = '7' WHERE chave = 'versao'"
                    )
                    if (atualizados7 == 0) {
                        try {
                            stmt.executeUpdate(
                                "INSERT INTO meta (chave, valor) VALUES ('versao', '7')"
                            )
                        } catch (e: java.sql.SQLException) {
                            if (e.sqlState != "23505") throw e
                        }
                    }
                }
            }
            if (lerVersaoPostgres() < 8) {
                // Fase 1: estado do cartão (Kan Do) — sinalizar,
                // concluir e arquivar. Mesmo padrão da v2/v6: o
                // `information_schema` protege o caso da coluna já
                // existir; o bump de versão segue o padrão
                // update-ou-insert anti-corrida da v5/v6/v7.
                conexao.createStatement().use { stmt ->
                    for (coluna in listOf("sinalizado", "concluido", "arquivado")) {
                        val temColuna = stmt.executeQuery(
                            "SELECT 1 FROM information_schema.columns " +
                                "WHERE table_name = 'cartoes' AND column_name = '$coluna'"
                        ).use { rs -> rs.next() }
                        if (!temColuna) {
                            stmt.executeUpdate(
                                "ALTER TABLE cartoes ADD COLUMN $coluna INTEGER NOT NULL DEFAULT 0"
                            )
                        }
                    }
                    val atualizados8 = stmt.executeUpdate(
                        "UPDATE meta SET valor = '8' WHERE chave = 'versao'"
                    )
                    if (atualizados8 == 0) {
                        try {
                            stmt.executeUpdate(
                                "INSERT INTO meta (chave, valor) VALUES ('versao', '8')"
                            )
                        } catch (e: java.sql.SQLException) {
                            if (e.sqlState != "23505") throw e
                        }
                    }
                }
            }
            if (lerVersaoPostgres() < 9) {
                // Registro datado do aceite dos Termos/Privacidade.
                // Colunas anuláveis: contas anteriores ficam com NULL,
                // sem data retroativa inventada. Mesmo padrão
                // anti-corrida das migrações anteriores; 42701
                // (duplicate_column) cobre dois containers adicionando
                // a mesma coluna ao mesmo tempo.
                conexao.createStatement().use { stmt ->
                    for ((coluna, tipo) in listOf(
                        "aceite_termos_em" to "BIGINT",
                        "aceite_termos_versao" to "TEXT"
                    )) {
                        val temColuna = stmt.executeQuery(
                            "SELECT 1 FROM information_schema.columns " +
                                "WHERE table_name = 'usuarios' AND column_name = '$coluna'"
                        ).use { rs -> rs.next() }
                        if (!temColuna) {
                            try {
                                stmt.executeUpdate(
                                    "ALTER TABLE usuarios ADD COLUMN $coluna $tipo"
                                )
                            } catch (e: java.sql.SQLException) {
                                if (e.sqlState != "42701") throw e
                            }
                        }
                    }
                    val atualizados9 = stmt.executeUpdate(
                        "UPDATE meta SET valor = '9' WHERE chave = 'versao'"
                    )
                    if (atualizados9 == 0) {
                        try {
                            stmt.executeUpdate(
                                "INSERT INTO meta (chave, valor) VALUES ('versao', '9')"
                            )
                        } catch (e: java.sql.SQLException) {
                            if (e.sqlState != "23505") throw e
                        }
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
        // Fecha o campo direto, sem passar pelo acessor: fechar uma
        // conexão morta não deve reabri-la só para fechá-la.
        synchronized(trava) {
            runCatching { conexaoInterna.close() }
        }
    }

    /** Descrição segura para log — nunca inclui a URL (tem senha). */
    fun descricao(): String = when (modo) {
        ModoBanco.SQLITE -> "sqlite:${caminho ?: "fluxo.db"}"
        ModoBanco.POSTGRES -> "postgres (DATABASE_URL)"
    }

    companion object {
        /** Intervalo mínimo entre validações `isValid` da conexão. */
        const val INTERVALO_VALIDACAO_MS: Long = 15_000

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
        /**
         * Converte `DATABASE_URL` (formato `postgres://`/`postgresql://`,
         * como a integração Neon da Vercel injeta) em configuração
         * Postgres. As credenciais saem da URL e vão por `Properties`:
         * o driver JDBC não aceita `usuario:senha@host` sem porta
         * explícita na URL (lê `senha@host` como porta e rejeita a URL)
         * e uma senha com `@`, `?`, `&`, `#` ou `/` também quebra o
         * parse. Passar usuário/senha por `Properties` imuniza contra
         * os dois problemas. Escapes `%XX` nas credenciais são
         * decodificados; `+` é preservado (não vira espaço).
         */
        fun converterDatabaseUrl(databaseUrl: String?): ConfigBanco.Postgres? {
            val bruto = databaseUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val (semEsquema, jdbc) = when {
                bruto.startsWith("postgres://") ->
                    bruto.removePrefix("postgres://") to "jdbc:postgresql://"
                bruto.startsWith("postgresql://") ->
                    bruto.removePrefix("postgresql://") to "jdbc:postgresql://"
                bruto.startsWith("jdbc:postgresql://") ->
                    bruto.removePrefix("jdbc:postgresql://") to "jdbc:postgresql://"
                bruto.startsWith("jdbc:") -> return ConfigBanco.Postgres(bruto)
                else -> throw IllegalArgumentException(
                    "DATABASE_URL inválida: esperado postgres:// ou jdbc:postgresql://"
                )
            }
            // O último '@' separa as credenciais do host: a senha pode
            // conter '@', '?', '#', '/' ou ':' — procurar o fim da
            // autoridade pelo primeiro '/' ou '?' falharia com esses
            // caracteres na senha. (O caminho e os parâmetros do Neon
            // não contêm '@', então o último '@' da URL é o divisor.)
            val arroba = semEsquema.lastIndexOf('@')
            val (usuario, senha, hostEResto) = if (arroba < 0) {
                Triple(null, null, semEsquema)
            } else {
                val credenciais = semEsquema.substring(0, arroba)
                val doisPontos = credenciais.indexOf(':')
                if (doisPontos < 0) {
                    Triple(decodificarPercentual(credenciais), null, semEsquema.substring(arroba + 1))
                } else {
                    Triple(
                        decodificarPercentual(credenciais.substring(0, doisPontos)),
                        decodificarPercentual(credenciais.substring(doisPontos + 1)),
                        semEsquema.substring(arroba + 1)
                    )
                }
            }
            // Host = até a primeira "/" ou "?" depois das credenciais.
            val fimHost = hostEResto.indexOfFirst { it == '/' || it == '?' }
                .takeIf { it >= 0 } ?: hostEResto.length
            val hostPort = hostEResto.substring(0, fimHost)
            val resto = hostEResto.substring(fimHost)
            var base = jdbc + hostPort + resto
            if (!base.contains("prepareThreshold=")) {
                base += if (base.contains("?")) "&prepareThreshold=0" else "?prepareThreshold=0"
            }
            return ConfigBanco.Postgres(base, usuario, senha)
        }

        /** Decodifica escapes `%XX` (UTF-8); `+` e `%` inválido ficam como estão. */
        private fun decodificarPercentual(texto: String): String {
            val bytes = ArrayList<Byte>()
            val saida = StringBuilder()
            var i = 0
            fun descarregar() {
                if (bytes.isNotEmpty()) {
                    saida.append(String(bytes.toByteArray(), Charsets.UTF_8))
                    bytes.clear()
                }
            }
            while (i < texto.length) {
                val c = texto[i]
                if (c == '%' && i + 2 < texto.length) {
                    val valor = texto.substring(i + 1, i + 3).toIntOrNull(16)
                    if (valor != null) {
                        bytes.add(valor.toByte())
                        i += 3
                        continue
                    }
                }
                descarregar()
                saida.append(c)
                i++
            }
            descarregar()
            return saida.toString()
        }

        fun postgres(jdbcUrl: String): Banco = Banco(ConfigBanco.Postgres(jdbcUrl))

        /**
         * Seleção por ambiente: `DATABASE_URL` manda (Postgres);
         * sem ela, SQLite local via `DB_PATH` (padrão `fluxo.db`).
         */
        fun criar(): Banco {
            val pg = converterDatabaseUrl(System.getenv("DATABASE_URL"))
            return if (pg != null) Banco(pg)
            else Banco(resolverCaminhoBanco(System.getenv("DB_PATH")))
        }
    }
}
