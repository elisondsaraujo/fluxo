package com.fluxo

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.sql.DriverManager
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FluxoTest {
    private lateinit var banco: Banco
    private lateinit var repo: Repositorio
    private lateinit var repoAuth: RepositorioAuth

    @BeforeEach
    fun setup() {
        banco = Banco(":memory:")
        repo = Repositorio(banco)
        repoAuth = RepositorioAuth(banco)
    }

    @AfterEach
    fun fechar() {
        banco.fechar()
    }

    // ------------------------- Banco / migração -------------------------

    @Test
    fun `migracao cria tabelas e marca user_version 9`() {
        assertTrue(banco.ping())
        banco.conexao.createStatement().use { stmt ->
            stmt.executeQuery("PRAGMA user_version").use { rs ->
                assertTrue(rs.next())
                assertEquals(9, rs.getInt(1))
            }
            stmt.executeQuery(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' " +
                    "AND name IN ('subtarefas', 'comentarios', 'anexos')"
            ).use { rs ->
                assertTrue(rs.next())
                assertEquals(3, rs.getInt(1))
            }
            // Tabelas de auth (v4) e a tabela de states OAuth (v5),
            // mais a coluna de dono dos quadros.
            stmt.executeQuery(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' " +
                    "AND name IN ('usuarios', 'sessoes', 'codigos_verificacao', 'oauth_states', 'tentativas_login')"
            ).use { rs ->
                assertTrue(rs.next())
                assertEquals(5, rs.getInt(1))
            }
            // Tabela do rate limit distribuído (v7).
            stmt.executeQuery(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'limites_rate'"
            ).use { rs ->
                assertTrue(rs.next())
                assertEquals(1, rs.getInt(1))
            }
            stmt.executeQuery("PRAGMA table_info(limites_rate)").use { rs ->
                val colunas = mutableListOf<String>()
                while (rs.next()) colunas += rs.getString("name")
                assertEquals(listOf("chave", "contador", "inicio_ms", "janela_ms"), colunas)
            }
            stmt.executeQuery("PRAGMA table_info(quadros)").use { rs ->
                val colunas = mutableListOf<String>()
                while (rs.next()) colunas += rs.getString("name")
                assertTrue(colunas.contains("usuario_id"))
            }
            // Registro datado do aceite dos termos (v9).
            stmt.executeQuery("PRAGMA table_info(usuarios)").use { rs ->
                val colunas = mutableListOf<String>()
                while (rs.next()) colunas += rs.getString("name")
                assertTrue(colunas.contains("aceite_termos_em"))
                assertTrue(colunas.contains("aceite_termos_versao"))
            }
        }
    }

    @Test
    fun `migracao v1 para v9 adiciona arquivado e tabelas de tarefas sem perder dados`() {
        val arquivo = File.createTempFile("fluxo-v1-", ".db")
        try {
            DriverManager.getConnection("jdbc:sqlite:${arquivo.absolutePath}").use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        "CREATE TABLE quadros (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "nome TEXT NOT NULL, cor TEXT NOT NULL DEFAULT '#0079bf', " +
                            "created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE colunas (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "quadro_id INTEGER NOT NULL REFERENCES quadros(id) ON DELETE CASCADE, " +
                            "nome TEXT NOT NULL, posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE cartoes (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "coluna_id INTEGER NOT NULL REFERENCES colunas(id) ON DELETE CASCADE, " +
                            "titulo TEXT NOT NULL, descricao TEXT NOT NULL DEFAULT '', " +
                            "prioridade TEXT NOT NULL DEFAULT 'media', data_limite TEXT, " +
                            "posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "INSERT INTO quadros (nome, cor, created_at) VALUES ('Antigo', '#0079bf', 1)"
                    )
                    stmt.executeUpdate("PRAGMA user_version = 1")
                }
            }
            val bancoV3 = Banco(arquivo.absolutePath)
            try {
                val repoV3 = Repositorio(bancoV3)
                bancoV3.conexao.createStatement().use { stmt ->
                    stmt.executeQuery("PRAGMA user_version").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(9, rs.getInt(1))
                    }
                }
                val lista = repoV3.listarQuadros()
                assertEquals(1, lista.size)
                assertEquals("Antigo", lista[0].nome)
                assertFalse(lista[0].arquivado)
            } finally {
                bancoV3.fechar()
            }
        } finally {
            arquivo.delete()
        }
    }

    @Test
    fun `migracao v2 para v9 cria tabelas de tarefas sem perder dados`() {
        val arquivo = File.createTempFile("fluxo-v2-", ".db")
        try {
            DriverManager.getConnection("jdbc:sqlite:${arquivo.absolutePath}").use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        "CREATE TABLE quadros (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "nome TEXT NOT NULL, cor TEXT NOT NULL DEFAULT '#0079bf', " +
                            "arquivado INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE colunas (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "quadro_id INTEGER NOT NULL REFERENCES quadros(id) ON DELETE CASCADE, " +
                            "nome TEXT NOT NULL, posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE cartoes (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "coluna_id INTEGER NOT NULL REFERENCES colunas(id) ON DELETE CASCADE, " +
                            "titulo TEXT NOT NULL, descricao TEXT NOT NULL DEFAULT '', " +
                            "prioridade TEXT NOT NULL DEFAULT 'media', data_limite TEXT, " +
                            "posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "INSERT INTO quadros (nome, cor, arquivado, created_at) VALUES ('Antigo', '#0079bf', 0, 1)"
                    )
                    stmt.executeUpdate(
                        "INSERT INTO colunas (quadro_id, nome, posicao, created_at) VALUES (1, 'A fazer', 0, 1)"
                    )
                    stmt.executeUpdate(
                        "INSERT INTO cartoes (coluna_id, titulo, descricao, prioridade, posicao, created_at) " +
                            "VALUES (1, 'Tarefa antiga', '', 'media', 0, 1)"
                    )
                    stmt.executeUpdate("PRAGMA user_version = 2")
                }
            }
            val bancoV3 = Banco(arquivo.absolutePath)
            try {
                val repoV3 = Repositorio(bancoV3)
                bancoV3.conexao.createStatement().use { stmt ->
                    stmt.executeQuery("PRAGMA user_version").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(9, rs.getInt(1))
                    }
                    stmt.executeQuery(
                        "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' " +
                            "AND name IN ('subtarefas', 'comentarios', 'anexos')"
                    ).use { rs ->
                        assertTrue(rs.next())
                        assertEquals(3, rs.getInt(1))
                    }
                }
                val cartao = repoV3.buscarCartao(1)!!
                assertEquals("Tarefa antiga", cartao.titulo)
                // As tabelas novas já funcionam sobre o banco migrado.
                val sub = repoV3.criarSubtarefa(cartao.id, "Primeiro passo")!!
                assertEquals(1, repoV3.listarSubtarefas(cartao.id)!!.size)
                assertEquals("Primeiro passo", sub.titulo)
            } finally {
                bancoV3.fechar()
            }
        } finally {
            arquivo.delete()
        }
    }

    // ------------------------- Reconexão -------------------------

    @Test
    fun `conexao fechada reabre sozinha na proxima operacao`() {
        // O Neon gratuito pausa o compute após ~5 min sem uso e a conexão
        // aberta na inicialização morre; o Banco deve reabrir sozinho em
        // vez de deixar o /health em 503 até o app reiniciar. Fecha-se a
        // conexão por baixo do Banco para simular a morte do socket.
        // Arquivo em disco (não `:memory:`): uma conexão nova para um
        // `:memory:` veria um banco vazio, sem tabelas nem dados.
        val arquivo = File.createTempFile("fluxo-reconexao-", ".db")
        try {
            val bancoArquivo = Banco(arquivo.absolutePath)
            try {
                val repoArquivo = Repositorio(bancoArquivo)
                assertTrue(bancoArquivo.ping())
                repoArquivo.criarQuadro("Antes", "branco", "#0079bf")
                assertEquals(1, repoArquivo.listarQuadros().size)

                bancoArquivo.conexao.close()

                // O ping do /health e a próxima operação reabrem sozinhas.
                assertTrue(bancoArquivo.ping())
                val lista = repoArquivo.listarQuadros()
                assertEquals(1, lista.size)
                assertEquals("Antes", lista[0].nome)
                repoArquivo.criarQuadro("Depois", "branco", "#0079bf")
                assertEquals(2, repoArquivo.listarQuadros().size)
            } finally {
                bancoArquivo.fechar()
            }
        } finally {
            arquivo.delete()
        }
    }

    // ------------------------- Quadros -------------------------

    @Test
    fun `criar quadro branco vem com 3 colunas e nenhum cartao`() {
        val quadro = repo.criarQuadro("Lançamento", "branco", "#0079bf")
        assertEquals("Lançamento", quadro.nome)
        assertEquals(listOf("A fazer", "Em andamento", "Concluído"), quadro.colunas.map { it.nome })
        assertEquals(listOf(0, 1, 2), quadro.colunas.map { it.posicao })
        assertTrue(quadro.colunas.all { it.cartoes.isEmpty() })
    }

    @Test
    fun `criar quadro consultorio vem com 5 colunas do fluxo de atendimento`() {
        val quadro = repo.criarQuadro("Clínica", "consultorio", "#519839")
        assertEquals(
            listOf("Agendado", "Triagem", "Em consulta", "Concluído", "Cancelado"),
            quadro.colunas.map { it.nome }
        )
        assertTrue(quadro.colunas.all { it.cartoes.isEmpty() })
    }

    @Test
    fun `modelo desconhecido rejeitado`() {
        assertThrows<IllegalArgumentException> {
            repo.criarQuadro("X", "inexistente", "#0079bf")
        }
    }

    @Test
    fun `listar quadros traz total de cartoes`() {
        val q1 = repo.criarQuadro("Q1", "branco", "#0079bf")
        repo.criarQuadro("Q2", "branco", "#0079bf")
        val coluna = q1.colunas[0]
        repo.criarCartao(coluna.id, "Tarefa 1", "", "media", null)
        repo.criarCartao(coluna.id, "Tarefa 2", "", "baixa", null)
        val lista = repo.listarQuadros()
        assertEquals(2, lista.size)
        assertEquals(2, lista.first { it.id == q1.id }.totalCartoes)
        assertEquals(0, lista.first { it.nome == "Q2" }.totalCartoes)
    }

    @Test
    fun `renomear quadro e trocar cor`() {
        val quadro = repo.criarQuadro("Antigo", "branco", "#0079bf")
        assertTrue(repo.renomearQuadro(quadro.id, "Novo", "#519839"))
        val depois = repo.buscarQuadro(quadro.id)!!
        assertEquals("Novo", depois.nome)
        assertEquals("#519839", depois.cor)
        assertFalse(repo.renomearQuadro(9999, "Nada", null))
    }

    @Test
    fun `excluir quadro apaga colunas e cartoes em cascata`() {
        val quadro = repo.criarQuadro("Apagar", "branco", "#0079bf")
        val cartao = repo.criarCartao(quadro.colunas[0].id, "T1", "", "media", null)!!
        assertTrue(repo.excluirQuadro(quadro.id))
        assertNull(repo.buscarQuadro(quadro.id))
        assertNull(repo.buscarCartao(cartao.id))
        assertFalse(repo.excluirQuadro(quadro.id))
    }

    @Test
    fun `buscar quadro inexistente retorna null`() {
        assertNull(repo.buscarQuadro(4242))
    }

    // ------------------------- Arquivamento -------------------------

    @Test
    fun `arquivar quadro some da lista e aparece em arquivados`() {
        val q1 = repo.criarQuadro("Ativo", "branco", "#0079bf")
        val q2 = repo.criarQuadro("Guardar", "branco", "#0079bf")
        assertTrue(repo.renomearQuadro(q2.id, null, null, true))
        assertEquals(listOf(q1.id), repo.listarQuadros().map { it.id })
        val arquivados = repo.listarArquivados()
        assertEquals(listOf(q2.id), arquivados.map { it.id })
        assertTrue(arquivados[0].arquivado)
        assertTrue(repo.buscarQuadro(q2.id)!!.arquivado)
    }

    @Test
    fun `restaurar quadro volta para a lista ativa`() {
        val quadro = repo.criarQuadro("Guardar", "branco", "#0079bf")
        repo.renomearQuadro(quadro.id, null, null, true)
        assertTrue(repo.listarQuadros().isEmpty())
        assertTrue(repo.renomearQuadro(quadro.id, null, null, false))
        assertEquals(listOf(quadro.id), repo.listarQuadros().map { it.id })
        assertTrue(repo.listarArquivados().isEmpty())
        assertFalse(repo.buscarQuadro(quadro.id)!!.arquivado)
    }

    @Test
    fun `excluir quadro arquivado remove definitivamente`() {
        val quadro = repo.criarQuadro("Guardar", "branco", "#0079bf")
        repo.criarCartao(quadro.colunas[0].id, "T1", "", "media", null)
        repo.renomearQuadro(quadro.id, null, null, true)
        assertTrue(repo.excluirQuadro(quadro.id))
        assertTrue(repo.listarArquivados().isEmpty())
        assertNull(repo.buscarQuadro(quadro.id))
        assertFalse(repo.renomearQuadro(9999, null, null, true))
    }

    // ------------------------- Duplicação -------------------------

    @Test
    fun `duplicar quadro copia colunas e cartoes`() {
        val origem = repo.criarQuadro("Original", "branco", "#519839")
        repo.criarCartao(origem.colunas[0].id, "A", "desc A", "alta", "2026-12-20")
        repo.criarCartao(origem.colunas[0].id, "B", "", "baixa", null)
        repo.criarCartao(origem.colunas[1].id, "C", "", "media", null)
        repo.criarColuna(origem.id, "Extra")
        val copia = repo.duplicarQuadro(origem.id)!!
        assertEquals("Original (cópia)", copia.nome)
        assertEquals("#519839", copia.cor)
        assertEquals(
            listOf("A fazer", "Em andamento", "Concluído", "Extra"),
            copia.colunas.map { it.nome }
        )
        assertEquals(listOf("A", "B"), copia.colunas[0].cartoes.map { it.titulo })
        assertEquals("desc A", copia.colunas[0].cartoes[0].descricao)
        assertEquals("alta", copia.colunas[0].cartoes[0].prioridade)
        assertEquals("2026-12-20", copia.colunas[0].cartoes[0].dataLimite)
        assertEquals(listOf("C"), copia.colunas[1].cartoes.map { it.titulo })
        // A origem não mudou e os ids são novos.
        assertEquals(2, repo.listarQuadros().size)
        assertTrue(copia.colunas.flatMap { it.cartoes }.all { it.id !in origem.colunas.flatMap { c -> c.cartoes }.map { c -> c.id } })
        assertNull(repo.duplicarQuadro(9999))
    }

    // ------------------------- Colunas -------------------------

    @Test
    fun `criar coluna vai para o fim do quadro`() {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        val coluna = repo.criarColuna(quadro.id, "Revisão")!!
        assertEquals(3, coluna.posicao)
        assertEquals(4, repo.buscarQuadro(quadro.id)!!.colunas.size)
        assertNull(repo.criarColuna(9999, "Nada"))
    }

    @Test
    fun `renomear coluna e reordenar`() {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        val ids = quadro.colunas.map { it.id }
        assertTrue(repo.editarColuna(ids[0], "Backlog", null))
        assertEquals("Backlog", repo.buscarColuna(ids[0])!!.nome)
        // Move "Backlog" (posição 0) para a posição 2 (fim).
        assertTrue(repo.editarColuna(ids[0], null, 2))
        val nomes = repo.buscarQuadro(quadro.id)!!.colunas.map { it.nome }
        assertEquals(listOf("Em andamento", "Concluído", "Backlog"), nomes)
        val posicoes = repo.buscarQuadro(quadro.id)!!.colunas.map { it.posicao }
        assertEquals(listOf(0, 1, 2), posicoes)
    }

    @Test
    fun `excluir coluna renumera as restantes e apaga cartoes`() {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        val meio = quadro.colunas[1]
        repo.criarCartao(meio.id, "Vai sumir", "", "media", null)
        assertTrue(repo.excluirColuna(meio.id))
        val depois = repo.buscarQuadro(quadro.id)!!
        assertEquals(listOf("A fazer", "Concluído"), depois.colunas.map { it.nome })
        assertEquals(listOf(0, 1), depois.colunas.map { it.posicao })
        assertFalse(repo.excluirColuna(meio.id))
    }

    // ------------------------- Cartões -------------------------

    @Test
    fun `criar cartao com todos os campos`() {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        val cartao = repo.criarCartao(
            quadro.colunas[0].id, "Ligar para o cliente",
            "Confirmar o horário da consulta", "alta", "2026-12-20"
        )!!
        assertEquals("Ligar para o cliente", cartao.titulo)
        assertEquals("Confirmar o horário da consulta", cartao.descricao)
        assertEquals("alta", cartao.prioridade)
        assertEquals("2026-12-20", cartao.dataLimite)
        assertEquals(0, cartao.posicao)
        assertNull(repo.criarCartao(9999, "Nada", "", "media", null))
    }

    @Test
    fun `editar cartao parcial mantem o resto`() {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        val cartao = repo.criarCartao(quadro.colunas[0].id, "T", "desc", "baixa", "2026-12-20")!!
        assertTrue(repo.editarCartao(cartao.id, "Novo título", null, null, null, false))
        val depois = repo.buscarCartao(cartao.id)!!
        assertEquals("Novo título", depois.titulo)
        assertEquals("desc", depois.descricao)
        assertEquals("baixa", depois.prioridade)
        assertEquals("2026-12-20", depois.dataLimite)
        assertFalse(repo.editarCartao(9999, "X", null, null, null, false))
    }

    @Test
    fun `remover data limite do cartao`() {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        val cartao = repo.criarCartao(quadro.colunas[0].id, "T", "", "media", "2026-12-20")!!
        assertTrue(repo.editarCartao(cartao.id, null, null, null, null, true))
        assertNull(repo.buscarCartao(cartao.id)!!.dataLimite)
    }

    @Test
    fun `excluir cartao renumera os restantes`() {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        val col = quadro.colunas[0].id
        val c1 = repo.criarCartao(col, "A", "", "media", null)!!
        val c2 = repo.criarCartao(col, "B", "", "media", null)!!
        repo.criarCartao(col, "C", "", "media", null)
        assertTrue(repo.excluirCartao(c2.id))
        val restantes = repo.buscarColuna(col)!!.cartoes
        assertEquals(listOf(c1.id, "C"), restantes.map { if (it.id == c1.id) it.id else it.titulo })
        assertEquals(listOf(0, 1), restantes.map { it.posicao })
        assertNull(repo.buscarCartao(c2.id))
    }

    // ------------------------- Estado do cartão (Fase 1, v8) -------------------------

    @Test
    fun `estado do cartao nasce desligado e muda sinalizado e concluido`() {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        val cartao = repo.criarCartao(quadro.colunas[0].id, "T", "", "media", null)!!
        assertFalse(cartao.sinalizado)
        assertFalse(cartao.concluido)
        assertFalse(cartao.arquivado)
        assertTrue(repo.atualizarEstadoCartao(cartao.id, sinalizado = true, concluido = null, arquivado = null))
        assertTrue(repo.buscarCartao(cartao.id)!!.sinalizado)
        // Atualização parcial: só o campo presente muda.
        assertTrue(repo.atualizarEstadoCartao(cartao.id, sinalizado = null, concluido = true, arquivado = null))
        val depois = repo.buscarCartao(cartao.id)!!
        assertTrue(depois.sinalizado)
        assertTrue(depois.concluido)
        // Nada para alterar não é erro e não muda nada.
        assertTrue(repo.atualizarEstadoCartao(cartao.id, null, null, null))
        assertTrue(repo.buscarCartao(cartao.id)!!.concluido)
        assertFalse(repo.atualizarEstadoCartao(9999, sinalizado = true, concluido = null, arquivado = null))
    }

    @Test
    fun `arquivar cartao esconde do quadro e volta ao restaurar`() {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        val col = quadro.colunas[0].id
        val c1 = repo.criarCartao(col, "A", "", "media", null)!!
        val c2 = repo.criarCartao(col, "B", "", "media", null)!!
        assertTrue(repo.atualizarEstadoCartao(c2.id, null, null, true))
        assertEquals(listOf(c1.id), repo.buscarColuna(col)!!.cartoes.map { it.id })
        assertEquals(1, repo.listarQuadros()[0].totalCartoes)
        val arquivados = repo.listarCartoesArquivados(quadro.id)!!
        assertEquals(listOf(c2.id), arquivados.map { it.id })
        assertTrue(arquivados[0].arquivado)
        assertTrue(repo.atualizarEstadoCartao(c2.id, null, null, false))
        assertEquals(listOf(c1.id, c2.id), repo.buscarColuna(col)!!.cartoes.map { it.id })
        assertEquals(2, repo.listarQuadros()[0].totalCartoes)
        assertEquals(0, repo.listarCartoesArquivados(quadro.id)!!.size)
        // Quadro inexistente: lista vazia (sem usuário, o repositório
        // não checa posse — a rota autenticada retorna 404 nesse caso).
        assertEquals(0, repo.listarCartoesArquivados(9999)!!.size)
    }

    @Test
    fun `migracao v7 para v9 adiciona estado do cartao sem perder dados`() {
        val arquivo = File.createTempFile("fluxo-v7-", ".db")
        try {
            DriverManager.getConnection("jdbc:sqlite:${arquivo.absolutePath}").use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        "CREATE TABLE quadros (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "nome TEXT NOT NULL, cor TEXT NOT NULL DEFAULT '#0079bf', " +
                            "arquivado INTEGER NOT NULL DEFAULT 0, usuario_id INTEGER, " +
                            "created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE colunas (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "quadro_id INTEGER NOT NULL REFERENCES quadros(id) ON DELETE CASCADE, " +
                            "nome TEXT NOT NULL, posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE cartoes (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "coluna_id INTEGER NOT NULL REFERENCES colunas(id) ON DELETE CASCADE, " +
                            "titulo TEXT NOT NULL, descricao TEXT NOT NULL DEFAULT '', " +
                            "prioridade TEXT NOT NULL DEFAULT 'media', data_limite TEXT, " +
                            "posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    // Um BD v7 real já tem `subtarefas` (criada na
                    // migração v3); `buscarCartao` conta subtarefas,
                    // então a fixture precisa dela — a migração v8 só
                    // adiciona colunas a `cartoes`, não cria a tabela.
                    stmt.executeUpdate(
                        "CREATE TABLE subtarefas (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "cartao_id INTEGER NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE, " +
                            "titulo TEXT NOT NULL, concluida INTEGER NOT NULL DEFAULT 0, " +
                            "posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE INDEX idx_subtarefas_cartao ON subtarefas(cartao_id, posicao)"
                    )
                    // Um BD v7 real já tem `usuarios` (migração v4); a
                    // v9 adiciona nela as colunas do aceite.
                    stmt.executeUpdate(
                        "CREATE TABLE usuarios (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "email TEXT NOT NULL UNIQUE, nome TEXT, senha_hash TEXT, " +
                            "provider TEXT NOT NULL DEFAULT 'email', provider_id TEXT, " +
                            "email_verificado INTEGER NOT NULL DEFAULT 0, " +
                            "created_at INTEGER NOT NULL, UNIQUE(provider, provider_id))"
                    )
                    stmt.executeUpdate(
                        "INSERT INTO quadros (nome, cor, arquivado, created_at) VALUES ('Antigo', '#0079bf', 0, 1)"
                    )
                    stmt.executeUpdate(
                        "INSERT INTO colunas (quadro_id, nome, posicao, created_at) VALUES (1, 'A fazer', 0, 1)"
                    )
                    stmt.executeUpdate(
                        "INSERT INTO cartoes (coluna_id, titulo, descricao, prioridade, posicao, created_at) " +
                            "VALUES (1, 'Tarefa antiga', '', 'media', 0, 1)"
                    )
                    stmt.executeUpdate("PRAGMA user_version = 7")
                }
            }
            val bancoV8 = Banco(arquivo.absolutePath)
            try {
                val repoV8 = Repositorio(bancoV8)
                bancoV8.conexao.createStatement().use { stmt ->
                    stmt.executeQuery("PRAGMA user_version").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(9, rs.getInt(1))
                    }
                }
                val cartao = repoV8.buscarCartao(1)!!
                assertEquals("Tarefa antiga", cartao.titulo)
                assertFalse(cartao.sinalizado)
                assertFalse(cartao.concluido)
                assertFalse(cartao.arquivado)
                assertTrue(repoV8.atualizarEstadoCartao(1, sinalizado = true, concluido = null, arquivado = null))
                assertTrue(repoV8.buscarCartao(1)!!.sinalizado)
            } finally {
                bancoV8.fechar()
            }
        } finally {
            arquivo.delete()
        }
    }

    @Test
    fun `migracao v8 para v9 adiciona aceite dos termos sem inventar data para conta existente`() {
        val arquivo = File.createTempFile("fluxo-v8-", ".db")
        try {
            DriverManager.getConnection("jdbc:sqlite:${arquivo.absolutePath}").use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        "CREATE TABLE quadros (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "nome TEXT NOT NULL, cor TEXT NOT NULL DEFAULT '#0079bf', " +
                            "arquivado INTEGER NOT NULL DEFAULT 0, usuario_id INTEGER, " +
                            "created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE usuarios (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "email TEXT NOT NULL UNIQUE, nome TEXT, senha_hash TEXT, " +
                            "provider TEXT NOT NULL DEFAULT 'email', provider_id TEXT, " +
                            "email_verificado INTEGER NOT NULL DEFAULT 0, " +
                            "created_at INTEGER NOT NULL, UNIQUE(provider, provider_id))"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE colunas (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "quadro_id INTEGER NOT NULL REFERENCES quadros(id) ON DELETE CASCADE, " +
                            "nome TEXT NOT NULL, posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE cartoes (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "coluna_id INTEGER NOT NULL REFERENCES colunas(id) ON DELETE CASCADE, " +
                            "titulo TEXT NOT NULL, descricao TEXT NOT NULL DEFAULT '', " +
                            "prioridade TEXT NOT NULL DEFAULT 'media', data_limite TEXT, " +
                            "posicao INTEGER NOT NULL, created_at INTEGER NOT NULL, " +
                            "sinalizado INTEGER NOT NULL DEFAULT 0, " +
                            "concluido INTEGER NOT NULL DEFAULT 0, " +
                            "arquivado INTEGER NOT NULL DEFAULT 0)"
                    )
                    stmt.executeUpdate(
                        "INSERT INTO usuarios (email, nome, senha_hash, provider, email_verificado, created_at) " +
                            "VALUES ('antiga@exemplo.com', 'Antiga', 'hash-antigo', 'email', 1, 123)"
                    )
                    stmt.executeUpdate(
                        "INSERT INTO quadros (nome, cor, arquivado, usuario_id, created_at) " +
                            "VALUES ('Quadro antigo', '#0079bf', 0, 1, 123)"
                    )
                    stmt.executeUpdate("PRAGMA user_version = 8")
                }
            }
            val bancoV9 = Banco(arquivo.absolutePath)
            try {
                val repoV9 = Repositorio(bancoV9)
                val repoAuthV9 = RepositorioAuth(bancoV9)
                bancoV9.conexao.createStatement().use { stmt ->
                    stmt.executeQuery("PRAGMA user_version").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(9, rs.getInt(1))
                    }
                }
                // Dados preservados; a conta anterior à v9 fica sem
                // registro de aceite (NULL), sem data retroativa.
                assertEquals("Quadro antigo", repoV9.listarQuadros()[0].nome)
                val antiga = repoAuthV9.buscarUsuarioPorEmail("antiga@exemplo.com")!!
                assertEquals("Antiga", antiga.nome)
                assertNull(antiga.aceiteTermosEm)
                assertNull(antiga.aceiteTermosVersao)
                // Re-registro da conta existente não preenche o campo.
                assertNull(repoAuthV9.criarUsuarioEmail("antiga@exemplo.com", Senhas.hash("outra-senha-123")))
                assertNull(repoAuthV9.buscarUsuarioPorEmail("antiga@exemplo.com")!!.aceiteTermosEm)
                // Conta nova criada sobre o banco migrado grava o aceite.
                val antes = System.currentTimeMillis()
                val idNova = repoAuthV9.criarUsuarioEmail("nova@exemplo.com", Senhas.hash("senha-boa-123"))!!
                val depois = System.currentTimeMillis()
                val nova = repoAuthV9.buscarUsuarioPorId(idNova)!!
                assertNotNull(nova.aceiteTermosEm)
                assertTrue(nova.aceiteTermosEm!! in antes..depois)
                assertEquals(RepositorioAuth.VERSAO_TERMOS_ACEITE, nova.aceiteTermosVersao)
            } finally {
                bancoV9.fechar()
            }
        } finally {
            arquivo.delete()
        }
    }

    // ------------------------- Mover -------------------------

    @Test
    fun `mover cartao para outra coluna vai para a posicao pedida`() {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        val origem = quadro.colunas[0].id
        val destino = quadro.colunas[1].id
        val c1 = repo.criarCartao(origem, "A", "", "media", null)!!
        repo.criarCartao(origem, "B", "", "media", null)
        val d1 = repo.criarCartao(destino, "X", "", "media", null)!!
        val movido = repo.moverCartao(c1.id, destino, 0)!!
        assertEquals(0, movido.posicao)
        val colDestino = repo.buscarColuna(destino)!!.cartoes
        assertEquals(listOf(c1.id, d1.id), colDestino.map { it.id })
        assertEquals(listOf(0, 1), colDestino.map { it.posicao })
        val colOrigem = repo.buscarColuna(origem)!!.cartoes
        assertEquals(1, colOrigem.size)
        assertEquals(0, colOrigem[0].posicao)
    }

    @Test
    fun `mover cartao dentro da mesma coluna reordena`() {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        val col = quadro.colunas[0].id
        val c1 = repo.criarCartao(col, "A", "", "media", null)!!
        val c2 = repo.criarCartao(col, "B", "", "media", null)!!
        val c3 = repo.criarCartao(col, "C", "", "media", null)!!
        repo.moverCartao(c1.id, col, 2)
        val ordem = repo.buscarColuna(col)!!.cartoes.map { it.id }
        assertEquals(listOf(c2.id, c3.id, c1.id), ordem)
        assertEquals(listOf(0, 1, 2), repo.buscarColuna(col)!!.cartoes.map { it.posicao })
    }

    @Test
    fun `mover para posicao alem do fim cai no fim sem buraco`() {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        val origem = quadro.colunas[0].id
        val destino = quadro.colunas[1].id
        val c1 = repo.criarCartao(origem, "A", "", "media", null)!!
        repo.criarCartao(destino, "X", "", "media", null)
        val movido = repo.moverCartao(c1.id, destino, 99)!!
        assertEquals(1, movido.posicao)
        assertEquals(listOf(0, 1), repo.buscarColuna(destino)!!.cartoes.map { it.posicao })
        assertTrue(repo.buscarColuna(origem)!!.cartoes.isEmpty())
    }

    @Test
    fun `mover cartao inexistente ou para coluna inexistente retorna null`() {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        val cartao = repo.criarCartao(quadro.colunas[0].id, "A", "", "media", null)!!
        assertNull(repo.moverCartao(9999, quadro.colunas[1].id, 0))
        assertNull(repo.moverCartao(cartao.id, 9999, 0))
    }

    @Test
    fun `posicoes continuam contiguas apos varias operacoes`() {
        val quadro = repo.criarQuadro("Clínica", "consultorio", "#0079bf")
        val agendado = quadro.colunas[0].id
        val triagem = quadro.colunas[1].id
        val ids = (1..5).map { repo.criarCartao(agendado, "Paciente $it", "", "media", null)!!.id }
        repo.moverCartao(ids[0], triagem, 0)
        repo.moverCartao(ids[4], triagem, 1)
        repo.excluirCartao(ids[2])
        repo.moverCartao(ids[1], agendado, 0)
        for (coluna in repo.buscarQuadro(quadro.id)!!.colunas) {
            val posicoes = coluna.cartoes.map { it.posicao }
            assertEquals(posicoes.indices.toList(), posicoes, "coluna ${coluna.nome} com buraco: $posicoes")
        }
        val triagemCartoes = repo.buscarColuna(triagem)!!.cartoes
        assertEquals(listOf(ids[0], ids[4]), triagemCartoes.map { it.id })
    }

    // ------------------------- Subtarefas -------------------------

    private fun cartaoDeTeste(): Long {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        return repo.criarCartao(quadro.colunas[0].id, "Tarefa", "desc", "media", null)!!.id
    }

    @Test
    fun `subtarefas crud e progresso do cartao`() {
        val cartaoId = cartaoDeTeste()
        val s1 = repo.criarSubtarefa(cartaoId, "Passo 1")!!
        val s2 = repo.criarSubtarefa(cartaoId, "Passo 2")!!
        val s3 = repo.criarSubtarefa(cartaoId, "Passo 3")!!
        assertEquals(listOf("Passo 1", "Passo 2", "Passo 3"), repo.listarSubtarefas(cartaoId)!!.map { it.titulo })
        assertEquals(listOf(0, 1, 2), repo.listarSubtarefas(cartaoId)!!.map { it.posicao })
        // Progresso 0/3 no cartão.
        assertEquals(3, repo.buscarCartao(cartaoId)!!.subtarefasTotal)
        assertEquals(0, repo.buscarCartao(cartaoId)!!.subtarefasConcluidas)
        // Alternar marca e desmarca.
        val marcada = repo.alternarSubtarefa(s1.id)!!
        assertTrue(marcada.concluida)
        assertEquals(1, repo.buscarCartao(cartaoId)!!.subtarefasConcluidas)
        assertFalse(repo.alternarSubtarefa(s1.id)!!.concluida)
        // Renomear.
        assertTrue(repo.editarSubtarefa(s2.id, "Passo 2 renomeado", null, null))
        assertEquals("Passo 2 renomeado", repo.listarSubtarefas(cartaoId)!![1].titulo)
        // Reordenar: o último vai para o início.
        assertTrue(repo.editarSubtarefa(s3.id, null, null, 0))
        assertEquals(listOf(s3.id, s1.id, s2.id), repo.listarSubtarefas(cartaoId)!!.map { it.id })
        assertEquals(listOf(0, 1, 2), repo.listarSubtarefas(cartaoId)!!.map { it.posicao })
        // Excluir renumera sem buraco.
        assertTrue(repo.excluirSubtarefa(s1.id))
        assertEquals(listOf(s3.id, s2.id), repo.listarSubtarefas(cartaoId)!!.map { it.id })
        assertEquals(listOf(0, 1), repo.listarSubtarefas(cartaoId)!!.map { it.posicao })
        assertEquals(2, repo.buscarCartao(cartaoId)!!.subtarefasTotal)
        assertFalse(repo.excluirSubtarefa(9999))
        assertFalse(repo.editarSubtarefa(9999, "X", null, null))
        assertNull(repo.alternarSubtarefa(9999))
    }

    @Test
    fun `subtarefa em cartao inexistente retorna null`() {
        assertNull(repo.criarSubtarefa(9999, "Nada"))
        assertNull(repo.listarSubtarefas(9999))
    }

    // ------------------------- Comentários -------------------------

    @Test
    fun `comentarios crud em ordem de criacao`() {
        val cartaoId = cartaoDeTeste()
        val c1 = repo.criarComentario(cartaoId, "Primeiro")!!
        val c2 = repo.criarComentario(cartaoId, "Segundo")!!
        assertEquals(listOf("Primeiro", "Segundo"), repo.listarComentarios(cartaoId)!!.map { it.texto })
        assertTrue(repo.excluirComentario(c1.id))
        assertEquals(listOf(c2.id), repo.listarComentarios(cartaoId)!!.map { it.id })
        assertFalse(repo.excluirComentario(9999))
        assertNull(repo.criarComentario(9999, "Nada"))
        assertNull(repo.listarComentarios(9999))
    }

    // ------------------------- Anexos -------------------------

    @Test
    fun `anexos guardam conteudo e respeitam limites`() {
        val cartaoId = cartaoDeTeste()
        val bytes = "conteúdo do arquivo".toByteArray(Charsets.UTF_8)
        val anexo = repo.criarAnexo(cartaoId, "nota.txt", "text/plain", bytes)!!
        assertEquals("nota.txt", anexo.nome)
        assertEquals("text/plain", anexo.tipoMime)
        assertEquals(bytes.size.toLong(), anexo.tamanho)
        val lista = repo.listarAnexos(cartaoId)!!
        assertEquals(listOf(anexo.id), lista.map { it.id })
        // O conteúdo volta byte a byte no download.
        val baixado = repo.buscarAnexo(anexo.id)!!
        assertEquals(bytes.toList(), baixado.conteudo.toList())
        // Máximo de 10 anexos por cartão.
        repeat(9) { repo.criarAnexo(cartaoId, "extra-$it.txt", "text/plain", byteArrayOf(1)) }
        assertEquals(10, repo.listarAnexos(cartaoId)!!.size)
        assertThrows<IllegalStateException> {
            repo.criarAnexo(cartaoId, "um-demais.txt", "text/plain", byteArrayOf(1))
        }
        assertTrue(repo.excluirAnexo(anexo.id))
        assertNull(repo.buscarAnexo(anexo.id))
        assertFalse(repo.excluirAnexo(9999))
        assertNull(repo.criarAnexo(9999, "nada.txt", "text/plain", byteArrayOf(1)))
        assertNull(repo.listarAnexos(9999))
    }

    @Test
    fun `excluir cartao apaga subtarefas comentarios e anexos em cascata`() {
        val cartaoId = cartaoDeTeste()
        repo.criarSubtarefa(cartaoId, "Passo")
        repo.criarComentario(cartaoId, "Obs")
        repo.criarAnexo(cartaoId, "a.txt", "text/plain", byteArrayOf(1, 2, 3))
        assertTrue(repo.excluirCartao(cartaoId))
        assertNull(repo.buscarCartao(cartaoId))
        assertNull(repo.listarSubtarefas(cartaoId))
        assertNull(repo.listarComentarios(cartaoId))
        assertNull(repo.listarAnexos(cartaoId))
    }

    // ------------------------- Detalhe do cartão -------------------------

    @Test
    fun `detalhe do cartao traz subtarefas comentarios e anexos`() {
        val cartaoId = cartaoDeTeste()
        repo.criarSubtarefa(cartaoId, "Passo 1")
        repo.criarSubtarefa(cartaoId, "Passo 2")
        repo.alternarSubtarefa(repo.listarSubtarefas(cartaoId)!![0].id)
        repo.criarComentario(cartaoId, "Lembrar de ligar")
        repo.criarAnexo(cartaoId, "doc.pdf", "application/pdf", byteArrayOf(9, 9))
        val detalhe = repo.buscarCartaoDetalhe(cartaoId)!!
        assertEquals("Tarefa", detalhe.titulo)
        assertEquals(2, detalhe.subtarefas.size)
        assertEquals(listOf("Lembrar de ligar"), detalhe.comentarios.map { it.texto })
        assertEquals(listOf("doc.pdf"), detalhe.anexos.map { it.nome })
        // O conteúdo do anexo NÃO vem no detalhe (só no download).
        assertNull(repo.buscarCartaoDetalhe(9999))
    }

    // ------------------------- Auth — migração v4 -------------------------

    @Test
    fun `migracao v3 para v9 cria tabelas de auth e coluna usuario_id sem perder dados`() {
        val arquivo = File.createTempFile("fluxo-v3-", ".db")
        try {
            DriverManager.getConnection("jdbc:sqlite:${arquivo.absolutePath}").use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        "CREATE TABLE quadros (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "nome TEXT NOT NULL, cor TEXT NOT NULL DEFAULT '#0079bf', " +
                            "arquivado INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE colunas (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "quadro_id INTEGER NOT NULL REFERENCES quadros(id) ON DELETE CASCADE, " +
                            "nome TEXT NOT NULL, posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE cartoes (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "coluna_id INTEGER NOT NULL REFERENCES colunas(id) ON DELETE CASCADE, " +
                            "titulo TEXT NOT NULL, descricao TEXT NOT NULL DEFAULT '', " +
                            "prioridade TEXT NOT NULL DEFAULT 'media', data_limite TEXT, " +
                            "posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    // A v3 já tem as tabelas de tarefas (buscarQuadro
                    // conta subtarefas) — a fixture v3 precisa delas.
                    stmt.executeUpdate(
                        "CREATE TABLE subtarefas (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "cartao_id INTEGER NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE, " +
                            "titulo TEXT NOT NULL, concluida INTEGER NOT NULL DEFAULT 0, " +
                            "posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE comentarios (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "cartao_id INTEGER NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE, " +
                            "texto TEXT NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE anexos (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "cartao_id INTEGER NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE, " +
                            "nome TEXT NOT NULL, tipo_mime TEXT NOT NULL DEFAULT 'application/octet-stream', " +
                            "tamanho INTEGER NOT NULL, conteudo BLOB NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "INSERT INTO quadros (nome, cor, arquivado, created_at) VALUES ('Antigo', '#0079bf', 0, 1)"
                    )
                    stmt.executeUpdate(
                        "INSERT INTO colunas (quadro_id, nome, posicao, created_at) VALUES (1, 'A fazer', 0, 1)"
                    )
                    stmt.executeUpdate(
                        "INSERT INTO cartoes (coluna_id, titulo, descricao, prioridade, posicao, created_at) " +
                            "VALUES (1, 'Tarefa antiga', '', 'media', 0, 1)"
                    )
                    stmt.executeUpdate("PRAGMA user_version = 3")
                }
            }
            val bancoV4 = Banco(arquivo.absolutePath)
            try {
                val repoV4 = Repositorio(bancoV4)
                val repoAuthV4 = RepositorioAuth(bancoV4)
                bancoV4.conexao.createStatement().use { stmt ->
                    stmt.executeQuery("PRAGMA user_version").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(9, rs.getInt(1))
                    }
                    stmt.executeQuery(
                        "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' " +
                            "AND name IN ('usuarios', 'sessoes', 'codigos_verificacao')"
                    ).use { rs ->
                        assertTrue(rs.next())
                        assertEquals(3, rs.getInt(1))
                    }
                }
                // Dados preservados e o quadro antigo continua órfão
                // (usuario_id NULL) até a primeira conta adotá-lo.
                val quadro = repoV4.buscarQuadro(1)!!
                assertEquals("Antigo", quadro.nome)
                assertEquals("Tarefa antiga", quadro.colunas[0].cartoes[0].titulo)
                assertFalse(repoV4.quadroPertenceA(1, 9999))
                val usuarioId = repoAuthV4.criarUsuarioEmail(
                    "dono@exemplo.com", Senhas.hash("senha-boa-123")
                )!!
                assertEquals(1, repoAuthV4.adotarOrfaos(usuarioId))
                assertTrue(repoV4.quadroPertenceA(1, usuarioId))
                assertEquals(listOf(1L), repoV4.listarQuadrosPara(usuarioId).map { it.id })
            } finally {
                bancoV4.fechar()
            }
        } finally {
            arquivo.delete()
        }
    }

    // ------------------------- OAuth state no banco -------------------------

    /**
     * O cenário real da produção: o /google gera o state numa
     * "instância" (um handle de banco) e o callback consome noutra.
     * Em memória isso falhava; no banco, qualquer instância valida
     * qualquer state — e o mesmo state não vale duas vezes.
     */
    @Test
    fun `oauth state gerado por uma instancia e consumido por outra`() {
        val arquivo = File.createTempFile("fluxo-oauth-", ".db")
        try {
            val banco1 = Banco(arquivo.absolutePath)
            val banco2 = Banco(arquivo.absolutePath)
            try {
                val estados1 = OAuthState(RepositorioAuth(banco1))
                val estados2 = OAuthState(RepositorioAuth(banco2))
                val state = estados1.gerar()
                assertTrue(estados2.consumir(state))
                // Uso único: o replay morre.
                assertFalse(estados1.consumir(state))
                assertFalse(estados2.consumir(state))
                // State que nunca existiu também morre.
                assertFalse(estados2.consumir(Tokens.gerar()))
            } finally {
                banco1.fechar()
                banco2.fechar()
            }
        } finally {
            arquivo.delete()
        }
    }

    @Test
    fun `oauth state fica so com o hash no banco`() {
        val state = OAuthState(repoAuth).gerar()
        banco.conexao.createStatement().use { stmt ->
            stmt.executeQuery("SELECT state_hash FROM oauth_states").use { rs ->
                assertTrue(rs.next())
                assertEquals(Tokens.hash(state), rs.getString(1))
                assertFalse(rs.next())
            }
        }
        assertTrue(OAuthState(repoAuth).consumir(state))
    }

    @Test
    fun `oauth state expira em 10 minutos e o expirado some no proximo gerar`() {
        val agora = System.currentTimeMillis()
        val hashAntigo = Tokens.hash("state-antigo")
        banco.conexao.createStatement().use { stmt ->
            stmt.executeUpdate(
                "INSERT INTO oauth_states (state_hash, criado_em) VALUES " +
                    "('$hashAntigo', ${agora - 11 * 60 * 1000})"
            )
        }
        assertFalse(OAuthState(repoAuth).consumir("state-antigo"))
        // O expirado continua lá até o próximo gerar expurgar.
        OAuthState(repoAuth).gerar()
        banco.conexao.createStatement().use { stmt ->
            stmt.executeQuery(
                "SELECT COUNT(*) FROM oauth_states WHERE state_hash = '$hashAntigo'"
            ).use { rs ->
                assertTrue(rs.next())
                assertEquals(0, rs.getInt(1))
            }
        }
    }

    @Test
    fun `migracao v4 para v9 cria oauth_states sem perder dados`() {
        val arquivo = File.createTempFile("fluxo-v4-", ".db")
        try {
            DriverManager.getConnection("jdbc:sqlite:${arquivo.absolutePath}").use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        "CREATE TABLE quadros (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "nome TEXT NOT NULL, cor TEXT NOT NULL DEFAULT '#0079bf', " +
                            "arquivado INTEGER NOT NULL DEFAULT 0, usuario_id INTEGER, " +
                            "created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE colunas (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "quadro_id INTEGER NOT NULL REFERENCES quadros(id) ON DELETE CASCADE, " +
                            "nome TEXT NOT NULL, posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE cartoes (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "coluna_id INTEGER NOT NULL REFERENCES colunas(id) ON DELETE CASCADE, " +
                            "titulo TEXT NOT NULL, descricao TEXT NOT NULL DEFAULT '', " +
                            "prioridade TEXT NOT NULL DEFAULT 'media', data_limite TEXT, " +
                            "posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE subtarefas (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "cartao_id INTEGER NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE, " +
                            "titulo TEXT NOT NULL, concluida INTEGER NOT NULL DEFAULT 0, " +
                            "posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE comentarios (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "cartao_id INTEGER NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE, " +
                            "texto TEXT NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE anexos (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "cartao_id INTEGER NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE, " +
                            "nome TEXT NOT NULL, tipo_mime TEXT NOT NULL DEFAULT 'application/octet-stream', " +
                            "tamanho INTEGER NOT NULL, conteudo BLOB NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE usuarios (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "email TEXT NOT NULL UNIQUE, nome TEXT, senha_hash TEXT, " +
                            "provider TEXT NOT NULL DEFAULT 'email', provider_id TEXT, " +
                            "email_verificado INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, " +
                            "UNIQUE(provider, provider_id))"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE sessoes (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "usuario_id INTEGER NOT NULL REFERENCES usuarios(id) ON DELETE CASCADE, " +
                            "token_hash TEXT NOT NULL UNIQUE, created_at INTEGER NOT NULL, " +
                            "expira_em INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE codigos_verificacao (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "email TEXT NOT NULL, codigo_hash TEXT NOT NULL, " +
                            "tentativas INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, " +
                            "expira_em INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "INSERT INTO quadros (nome, cor, arquivado, created_at) VALUES ('Antigo', '#0079bf', 0, 1)"
                    )
                    stmt.executeUpdate("PRAGMA user_version = 4")
                }
            }
            val bancoV5 = Banco(arquivo.absolutePath)
            try {
                val repoV5 = Repositorio(bancoV5)
                val repoAuthV5 = RepositorioAuth(bancoV5)
                bancoV5.conexao.createStatement().use { stmt ->
                    stmt.executeQuery("PRAGMA user_version").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(9, rs.getInt(1))
                    }
                    stmt.executeQuery(
                        "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' " +
                            "AND name = 'oauth_states'"
                    ).use { rs ->
                        assertTrue(rs.next())
                        assertEquals(1, rs.getInt(1))
                    }
                }
                assertEquals("Antigo", repoV5.buscarQuadro(1)!!.nome)
                // A tabela nova já funciona sobre o banco migrado.
                val state = OAuthState(repoAuthV5).gerar()
                assertTrue(OAuthState(repoAuthV5).consumir(state))
            } finally {
                bancoV5.fechar()
            }
        } finally {
            arquivo.delete()
        }
    }

    // ------------------------- Auth — senhas -------------------------

    @Test
    fun `senha hash pbkdf2 verifica certo e errado e nunca repete o hash`() {
        val hash1 = Senhas.hash("senha-boa-123")
        val hash2 = Senhas.hash("senha-boa-123")
        assertTrue(hash1.startsWith("pbkdf2\$600000\$"))
        assertEquals(600000, Senhas.iteracoesDe(hash1))
        assertTrue(Senhas.verificar("senha-boa-123", hash1))
        assertFalse(Senhas.verificar("senha-errada", hash1))
        // Sal aleatório: o mesmo texto gera hashes diferentes.
        assertTrue(hash1 != hash2)
        assertTrue(Senhas.verificar("senha-boa-123", hash2))
        // Hash inválido ou vazio nunca valida.
        assertFalse(Senhas.verificar("senha-boa-123", "não-é-um-hash"))
        assertFalse(Senhas.verificar("senha-boa-123", ""))
    }

    @Test
    fun `tamanho da senha cadastro 8 a 128 e login ate 1024`() {
        assertNotNull(Senhas.erroTamanhoCadastro("curta"))
        assertNotNull(Senhas.erroTamanhoCadastro("a".repeat(129)))
        assertNull(Senhas.erroTamanhoCadastro("senha-boa-123"))
        assertNull(Senhas.erroTamanhoCadastro("a".repeat(128)))
        assertFalse(Senhas.aceitaNoLogin("a".repeat(1025)))
        assertTrue(Senhas.aceitaNoLogin("a".repeat(1024)))
        assertTrue(Senhas.aceitaNoLogin("senha"))
        // Vazia passa no teto (o login recusa depois, com o 401
        // genérico, porque o hash não bate) — o teto só corta o longo.
        assertTrue(Senhas.aceitaNoLogin(""))
    }

    @Test
    fun `hash falso custa o mesmo e nao valida nada`() {
        // hashFalso só existe para equalizar o tempo do login: roda o
        // PBKDF2 com o mesmo custo do hash real e descarta o resultado.
        Senhas.hashFalso("qualquer-senha")
        assertFalse(Senhas.verificar("qualquer-senha", Senhas.hash("outra-senha-123")))
    }

    // ------------------------- Auth — usuários -------------------------

    @Test
    fun `criar usuario normaliza email e rejeita duplicata`() {
        val id = repoAuth.criarUsuarioEmail("  Ana@Exemplo.COM ", Senhas.hash("senha-boa-123"))!!
        val usuario = repoAuth.buscarUsuarioPorEmail("ana@exemplo.com")!!
        assertEquals(id, usuario.id)
        assertEquals("ana@exemplo.com", usuario.email)
        assertEquals("email", usuario.provider)
        assertFalse(usuario.emailVerificado)
        assertNotNull(usuario.senhaHash)
        assertNull(usuario.providerId)
        // Sem nome no registro, o perfil usa o prefixo do e-mail.
        assertEquals("ana", usuario.nome)
        assertEquals(usuario, repoAuth.buscarUsuarioPorId(id))
        // E-mail já cadastrado (qualquer caixa) não cria outro.
        assertNull(repoAuth.criarUsuarioEmail("ANA@exemplo.com", Senhas.hash("outra-senha-123")))
        assertNull(repoAuth.buscarUsuarioPorEmail("inexistente@exemplo.com"))
        assertNull(repoAuth.buscarUsuarioPorId(9999))
    }

    @Test
    fun `marcar email verificado e trocar senha revoga sessoes`() {
        val id = repoAuth.criarUsuarioEmail("ana@exemplo.com", Senhas.hash("senha-antiga-1"))!!
        val token = repoAuth.criarSessao(id)
        assertNotNull(repoAuth.buscarSessao(token))
        repoAuth.atualizarSenhaERevogarSessoes(id, Senhas.hash("senha-nova-123"))
        // A sessão antiga morreu com a troca.
        assertNull(repoAuth.buscarSessao(token))
        val usuario = repoAuth.buscarUsuarioPorId(id)!!
        assertTrue(Senhas.verificar("senha-nova-123", usuario.senhaHash!!))
        assertFalse(Senhas.verificar("senha-antiga-1", usuario.senhaHash!!))
        repoAuth.marcarEmailVerificado(id)
        assertTrue(repoAuth.buscarUsuarioPorId(id)!!.emailVerificado)
    }

    // ------------------------- Auth — códigos -------------------------

    @Test
    fun `codigo de 6 digitos valida uma vez e depois some`() {
        val email = "ana@exemplo.com"
        val codigo = repoAuth.salvarCodigo(email)
        assertEquals(6, codigo.length)
        assertTrue(codigo.all { it.isDigit() })
        assertTrue(repoAuth.validarCodigo(email, codigo))
        // Código consumido: não vale de novo.
        repoAuth.consumirCodigo(email)
        assertFalse(repoAuth.validarCodigo(email, codigo))
        assertNull(repoAuth.buscarCodigo(email))
    }

    @Test
    fun `codigo errado 5 vezes bloqueia ate o correto`() {
        val email = "ana@exemplo.com"
        val codigo = repoAuth.salvarCodigo(email)
        repeat(5) { assertFalse(repoAuth.validarCodigo(email, "000000")) }
        // Cinco tentativas gastas: nem o código certo passa mais.
        assertFalse(repoAuth.validarCodigo(email, codigo))
        assertEquals(5, repoAuth.buscarCodigo(email)!!.tentativas)
    }

    @Test
    fun `codigo expirado nao valida e reenvio respeita 60 segundos`() {
        val email = "ana@exemplo.com"
        val codigo = repoAuth.salvarCodigo(email)
        // Recém-criado: ainda não pode reenviar.
        assertFalse(repoAuth.podeReenviarCodigo(repoAuth.buscarCodigo(email)))
        assertTrue(repoAuth.podeReenviarCodigo(null))
        // Envelhece o código no banco: 61 s depois, pode reenviar.
        banco.conexao.prepareStatement(
            "UPDATE codigos_verificacao SET created_at = ? WHERE email = ?"
        ).use { stmt ->
            stmt.setLong(1, System.currentTimeMillis() - 61_000)
            stmt.setString(2, email)
            stmt.executeUpdate()
        }
        assertTrue(repoAuth.podeReenviarCodigo(repoAuth.buscarCodigo(email)))
        // E expira aos 10 min: nem o código certo passa.
        banco.conexao.prepareStatement(
            "UPDATE codigos_verificacao SET created_at = ?, expira_em = ? WHERE email = ?"
        ).use { stmt ->
            stmt.setLong(1, System.currentTimeMillis() - 11 * 60_000)
            stmt.setLong(2, System.currentTimeMillis() - 60_000)
            stmt.setString(3, email)
            stmt.executeUpdate()
        }
        assertFalse(repoAuth.validarCodigo(email, codigo))
    }

    // ------------------------- Auth — sessões e tokens -------------------------

    @Test
    fun `token de sessao unico busca revoga e expira em 7 dias`() {
        val id = repoAuth.criarUsuarioEmail("ana@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val token1 = repoAuth.criarSessao(id)
        val token2 = repoAuth.criarSessao(id)
        assertTrue(token1.length == 43)
        assertTrue(token1 != token2)
        assertEquals(id, repoAuth.buscarSessao(token1)!!.usuarioId)
        assertEquals(id, repoAuth.buscarSessao(token2)!!.usuarioId)
        // Token desconhecido ou vazio não abre sessão.
        assertNull(repoAuth.buscarSessao("token-inexistente"))
        assertNull(repoAuth.buscarSessao(""))
        // Revogar mata só aquela sessão.
        repoAuth.revogarSessao(token1)
        assertNull(repoAuth.buscarSessao(token1))
        assertNotNull(repoAuth.buscarSessao(token2))
        // Sessão expirada não vale e o expurgo a remove.
        banco.conexao.prepareStatement(
            "UPDATE sessoes SET expira_em = ? WHERE token_hash = ?"
        ).use { stmt ->
            stmt.setLong(1, System.currentTimeMillis() - 1_000)
            stmt.setString(2, Tokens.hash(token2))
            stmt.executeUpdate()
        }
        assertNull(repoAuth.buscarSessao(token2))
        assertEquals(1, repoAuth.expurgarExpirados())
        assertNull(repoAuth.buscarSessao(token2))
    }

    @Test
    fun `hash do token e deterministico e nunca guarda o token em claro`() {
        val token = Tokens.gerar()
        assertEquals(Tokens.hash(token), Tokens.hash(token))
        assertTrue(Tokens.hash(token).length == 64)
        assertTrue(Tokens.hash(token).all { it in '0'..'9' || it in 'a'..'f' })
        assertTrue(Tokens.gerar() != Tokens.gerar())
    }

    @Test
    fun `registro com nome grava o nome e sem nome usa o prefixo do email`() {
        val idComNome = repoAuth.criarUsuarioEmail(
            "ana@exemplo.com", Senhas.hash("senha-boa-123"), "Ana Silva"
        )!!
        assertEquals("Ana Silva", repoAuth.buscarUsuarioPorId(idComNome)!!.nome)
        val idSemNome = repoAuth.criarUsuarioEmail(
            "bruno@exemplo.com", Senhas.hash("senha-boa-123")
        )!!
        assertEquals("bruno", repoAuth.buscarUsuarioPorId(idSemNome)!!.nome)
        // Nome em branco também cai no prefixo.
        val idBranco = repoAuth.criarUsuarioEmail(
            "carla@exemplo.com", Senhas.hash("senha-boa-123"), "   "
        )!!
        assertEquals("carla", repoAuth.buscarUsuarioPorId(idBranco)!!.nome)
    }

    @Test
    fun `cadastro por email e criacao via google gravam aceite datado e versao`() {
        val antesEmail = System.currentTimeMillis()
        val idEmail = repoAuth.criarUsuarioEmail("ana@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val depoisEmail = System.currentTimeMillis()
        val ana = repoAuth.buscarUsuarioPorId(idEmail)!!
        assertNotNull(ana.aceiteTermosEm)
        assertTrue(ana.aceiteTermosEm!! in antesEmail..depoisEmail)
        assertEquals(RepositorioAuth.VERSAO_TERMOS_ACEITE, ana.aceiteTermosVersao)
        assertEquals("2026-12-12", RepositorioAuth.VERSAO_TERMOS_ACEITE)

        // Re-registro não sobrescreve o aceite já registrado.
        banco.conexao.prepareStatement(
            "UPDATE usuarios SET aceite_termos_em = 111, aceite_termos_versao = 'antiga' WHERE id = ?"
        ).use { stmt ->
            stmt.setLong(1, idEmail)
            stmt.executeUpdate()
        }
        assertNull(repoAuth.criarUsuarioEmail("ana@exemplo.com", Senhas.hash("outra-senha-123")))
        val anaDepois = repoAuth.buscarUsuarioPorId(idEmail)!!
        assertEquals(111L, anaDepois.aceiteTermosEm)
        assertEquals("antiga", anaDepois.aceiteTermosVersao)

        // Criação via Google grava instante e versão; login seguinte
        // da mesma conta não sobrescreve.
        val antesGoogle = System.currentTimeMillis()
        val resultado = repoAuth.criarOuBuscarUsuarioOAuth("google", "sub-aceite", "g@exemplo.com", true)
        val depoisGoogle = System.currentTimeMillis()
        assertTrue(resultado is RepositorioAuth.ResultadoOAuth.Ok)
        val ok = resultado
        assertTrue(ok.criado)
        val google = repoAuth.buscarUsuarioPorId(ok.usuarioId)!!
        assertNotNull(google.aceiteTermosEm)
        assertTrue(google.aceiteTermosEm!! in antesGoogle..depoisGoogle)
        assertEquals(RepositorioAuth.VERSAO_TERMOS_ACEITE, google.aceiteTermosVersao)
        banco.conexao.prepareStatement(
            "UPDATE usuarios SET aceite_termos_em = 222, aceite_termos_versao = 'antiga' WHERE id = ?"
        ).use { stmt ->
            stmt.setLong(1, ok.usuarioId)
            stmt.executeUpdate()
        }
        val deNovo = repoAuth.criarOuBuscarUsuarioOAuth("google", "sub-aceite", "g@exemplo.com", true)
        assertFalse((deNovo as RepositorioAuth.ResultadoOAuth.Ok).criado)
        val googleDepois = repoAuth.buscarUsuarioPorId(ok.usuarioId)!!
        assertEquals(222L, googleDepois.aceiteTermosEm)
        assertEquals("antiga", googleDepois.aceiteTermosVersao)

        // Conversão de conta pendente preserva o aceite do cadastro
        // por e-mail (não é criação nova).
        val idPendente = repoAuth.criarUsuarioEmail("pendente@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val aceitePendente = repoAuth.buscarUsuarioPorId(idPendente)!!.aceiteTermosEm
        assertNotNull(aceitePendente)
        val conversao = repoAuth.criarOuBuscarUsuarioOAuth("google", "sub-pendente", "pendente@exemplo.com", true)
        assertFalse((conversao as RepositorioAuth.ResultadoOAuth.Ok).criado)
        assertEquals(aceitePendente, repoAuth.buscarUsuarioPorId(idPendente)!!.aceiteTermosEm)
    }

    // ------------------------- Auth — Google / OAuth -------------------------

    @Test
    fun `userinfo mockado do google traz o display name`() {
        val info = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"sub":"123","email":"g@exemplo.com","email_verified":true,"name":"Fulana de Tal"}"""
        ) as kotlinx.serialization.json.JsonObject
        val usuario = GoogleOAuth.usuarioDeUserinfo(info)
        assertEquals("123", usuario.sub)
        assertEquals("g@exemplo.com", usuario.email)
        assertTrue(usuario.emailVerificado)
        assertEquals("Fulana de Tal", usuario.nome)
        // Sem `name`, o nome fica null (o repositório usa o prefixo).
        val semNome = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"sub":"124","email":"h@exemplo.com","email_verified":true}"""
        ) as kotlinx.serialization.json.JsonObject
        assertNull(GoogleOAuth.usuarioDeUserinfo(semNome).nome)
        // Sem sub ou sem e-mail, o userinfo é inválido.
        assertThrows<RuntimeException> {
            GoogleOAuth.usuarioDeUserinfo(
                kotlinx.serialization.json.Json.parseToJsonElement(
                    """{"email":"x@exemplo.com","email_verified":true}"""
                ) as kotlinx.serialization.json.JsonObject
            )
        }
        assertThrows<RuntimeException> {
            GoogleOAuth.usuarioDeUserinfo(
                kotlinx.serialization.json.Json.parseToJsonElement(
                    """{"sub":"125","email_verified":true}"""
                ) as kotlinx.serialization.json.JsonObject
            )
        }
    }

    @Test
    fun `oauth grava o nome do userinfo e atualiza no login seguinte`() {
        val info = GoogleOAuth.usuarioDeUserinfo(
            kotlinx.serialization.json.Json.parseToJsonElement(
                """{"sub":"sub-123","email":"g@exemplo.com","email_verified":true,"name":"Fulana de Tal"}"""
            ) as kotlinx.serialization.json.JsonObject
        )
        val resultado = repoAuth.criarOuBuscarUsuarioOAuth(
            "google", info.sub, info.email, info.emailVerificado, info.nome
        )
        assertTrue(resultado is RepositorioAuth.ResultadoOAuth.Ok)
        val id = (resultado as RepositorioAuth.ResultadoOAuth.Ok).usuarioId
        assertEquals("Fulana de Tal", repoAuth.buscarUsuarioPorId(id)!!.nome)
        // O Google mudou o display name: o próximo login atualiza o perfil.
        val deNovo = repoAuth.criarOuBuscarUsuarioOAuth(
            "google", "sub-123", "g@exemplo.com", true, "Fulana Souza"
        )
        assertEquals(id, (deNovo as RepositorioAuth.ResultadoOAuth.Ok).usuarioId)
        assertEquals("Fulana Souza", repoAuth.buscarUsuarioPorId(id)!!.nome)
        // Sem nome no userinfo, o nome existente é preservado (não apaga).
        repoAuth.criarOuBuscarUsuarioOAuth("google", "sub-123", "g@exemplo.com", true, null)
        assertEquals("Fulana Souza", repoAuth.buscarUsuarioPorId(id)!!.nome)
    }

    @Test
    fun `oauth cria usuario google verificado e reencontra pelo mesmo sub`() {
        val resultado = repoAuth.criarOuBuscarUsuarioOAuth("google", "sub-123", "g@exemplo.com", true)
        assertTrue(resultado is RepositorioAuth.ResultadoOAuth.Ok)
        val id = (resultado as RepositorioAuth.ResultadoOAuth.Ok).usuarioId
        val usuario = repoAuth.buscarUsuarioPorId(id)!!
        assertEquals("google", usuario.provider)
        assertEquals("sub-123", usuario.providerId)
        assertTrue(usuario.emailVerificado)
        assertNull(usuario.senhaHash)
        // Segundo login com o mesmo sub reencontra a mesma conta.
        val deNovo = repoAuth.criarOuBuscarUsuarioOAuth("google", "sub-123", "g@exemplo.com", true)
        assertEquals(id, (deNovo as RepositorioAuth.ResultadoOAuth.Ok).usuarioId)
    }

    @Test
    fun `oauth recusa email nao verificado pelo google sem criar conta`() {
        val resultado = repoAuth.criarOuBuscarUsuarioOAuth("google", "sub-9", "novo@exemplo.com", false)
        assertTrue(resultado is RepositorioAuth.ResultadoOAuth.EmailNaoVerificado)
        assertNull(repoAuth.buscarUsuarioPorEmail("novo@exemplo.com"))
    }

    @Test
    fun `oauth recusa email de outro provedor e mesmo provedor com outro sub`() {
        // Conta de e-mail VERIFICADA: a regra estrita vale e o Google é
        // recusado com conflito (conta pendente, sem verificação, é
        // convertida — ver o teste seguinte).
        val idAna = repoAuth.criarUsuarioEmail("ana@exemplo.com", Senhas.hash("senha-boa-123"))!!
        repoAuth.marcarEmailVerificado(idAna)
        val outroProvider = repoAuth.criarOuBuscarUsuarioOAuth("google", "sub-1", "ana@exemplo.com", true)
        assertTrue(outroProvider is RepositorioAuth.ResultadoOAuth.EmailDeOutroProvedor)
        assertEquals("email", (outroProvider as RepositorioAuth.ResultadoOAuth.EmailDeOutroProvedor).providerExistente)
        assertNull(repoAuth.buscarUsuarioPorEmail("ana@exemplo.com")!!.providerId)
        // Conta Google existente, outro sub: conflito, sem vincular.
        repoAuth.criarOuBuscarUsuarioOAuth("google", "sub-2", "g@exemplo.com", true)
        val outroSub = repoAuth.criarOuBuscarUsuarioOAuth("google", "sub-3", "g@exemplo.com", true)
        assertTrue(outroSub is RepositorioAuth.ResultadoOAuth.EmailDeOutroProvedor)
        assertEquals("sub-2", repoAuth.buscarUsuarioPorEmail("g@exemplo.com")!!.providerId)
    }

    @Test
    fun `oauth converte conta de email nao verificada em conta google`() {
        // Cadastro pendente morto: criado sem Resend, nunca verificável.
        val id = repoAuth.criarUsuarioEmail("pendente@exemplo.com", Senhas.hash("senha-boa-123"), "Ana")!!
        val resultado = repoAuth.criarOuBuscarUsuarioOAuth(
            "google", "sub-9", "pendente@exemplo.com", true, "Ana Google"
        )
        assertTrue(resultado is RepositorioAuth.ResultadoOAuth.Ok)
        val ok = resultado as RepositorioAuth.ResultadoOAuth.Ok
        assertEquals(id, ok.usuarioId)
        assertFalse(ok.criado) // a conta já existia — foi convertida, não criada
        val usuario = repoAuth.buscarUsuarioPorId(id)!!
        assertEquals("google", usuario.provider)
        assertEquals("sub-9", usuario.providerId)
        assertTrue(usuario.emailVerificado)
        assertNull(usuario.senhaHash) // a senha morre: entra só pelo Google
        assertEquals("Ana Google", usuario.nome) // nome do Google informado
        // O login seguinte com o mesmo sub reencontra a mesma conta.
        val deNovo = repoAuth.criarOuBuscarUsuarioOAuth("google", "sub-9", "pendente@exemplo.com", true)
        assertEquals(id, (deNovo as RepositorioAuth.ResultadoOAuth.Ok).usuarioId)
    }

    @Test
    fun `oauth converte conta pendente e preserva o nome sem nome do google`() {
        val id = repoAuth.criarUsuarioEmail("pendente@exemplo.com", Senhas.hash("senha-boa-123"), "Ana")!!
        val resultado = repoAuth.criarOuBuscarUsuarioOAuth(
            "google", "sub-9", "pendente@exemplo.com", true, null
        )
        assertTrue(resultado is RepositorioAuth.ResultadoOAuth.Ok)
        assertEquals(id, (resultado as RepositorioAuth.ResultadoOAuth.Ok).usuarioId)
        assertEquals("Ana", repoAuth.buscarUsuarioPorId(id)!!.nome)
        assertNull(repoAuth.buscarUsuarioPorId(id)!!.senhaHash)
    }

    @Test
    fun `oauth mantem conflito para conta de email verificada`() {
        val id = repoAuth.criarUsuarioEmail("ana@exemplo.com", Senhas.hash("senha-boa-123"))!!
        repoAuth.marcarEmailVerificado(id)
        val resultado = repoAuth.criarOuBuscarUsuarioOAuth("google", "sub-1", "ana@exemplo.com", true)
        assertTrue(resultado is RepositorioAuth.ResultadoOAuth.EmailDeOutroProvedor)
        assertEquals("email", resultado.providerExistente)
        val usuario = repoAuth.buscarUsuarioPorId(id)!!
        assertEquals("email", usuario.provider)
        assertNull(usuario.providerId)
        assertTrue(usuario.emailVerificado)
        assertNotNull(usuario.senhaHash) // a senha continua valendo
    }

    @Test
    fun `oauth nao converte conta pendente quando google nao verificou o email`() {
        val id = repoAuth.criarUsuarioEmail("pendente@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val resultado = repoAuth.criarOuBuscarUsuarioOAuth("google", "sub-9", "pendente@exemplo.com", false)
        assertTrue(resultado is RepositorioAuth.ResultadoOAuth.EmailNaoVerificado)
        val usuario = repoAuth.buscarUsuarioPorId(id)!!
        assertEquals("email", usuario.provider)
        assertNull(usuario.providerId)
        assertFalse(usuario.emailVerificado)
        assertNotNull(usuario.senhaHash) // nada mudou na conta pendente
    }

    // ------------------------- Auth — isolamento por usuário -------------------------

    @Test
    fun `usuario B nao ve nem mexe nos quadros de A`() {
        val idA = repoAuth.criarUsuarioEmail("a@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val idB = repoAuth.criarUsuarioEmail("b@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val quadroA = repo.criarQuadroPara(idA, "Quadro de A", "branco", "#0079bf")
        val cartaoA = repo.criarCartao(quadroA.colunas[0].id, "Tarefa de A", "", "media", null)!!
        val subA = repo.criarSubtarefa(cartaoA.id, "Passo de A")!!
        val comA = repo.criarComentario(cartaoA.id, "Obs de A")!!
        val anexoA = repo.criarAnexo(cartaoA.id, "a.txt", "text/plain", byteArrayOf(1))!!
        // Listas: B não vê nada de A.
        assertEquals(listOf(quadroA.id), repo.listarQuadrosPara(idA).map { it.id })
        assertTrue(repo.listarQuadrosPara(idB).isEmpty())
        assertTrue(repo.listarArquivadosPara(idB).isEmpty())
        // Busca e posse: B recebe null/false (sem revelar que existe).
        assertNull(repo.buscarQuadroPara(quadroA.id, idB))
        assertNotNull(repo.buscarQuadroPara(quadroA.id, idA))
        assertTrue(repo.quadroPertenceA(quadroA.id, idA))
        assertFalse(repo.quadroPertenceA(quadroA.id, idB))
        assertFalse(repo.quadroPertenceA(9999, idA))
        // Duplicar: B não duplica o quadro de A; A duplica o seu.
        assertNull(repo.duplicarQuadroPara(quadroA.id, idB))
        val copiaA = repo.duplicarQuadroPara(quadroA.id, idA)!!
        assertEquals("Quadro de A (cópia)", copiaA.nome)
        assertEquals(listOf(copiaA.id), repo.listarQuadrosPara(idA).map { it.id }.filter { it != quadroA.id })
        // Resolvers de dono: todos apontam para o quadro de A.
        assertEquals(quadroA.id, repo.quadroIdDaColuna(quadroA.colunas[0].id))
        assertEquals(quadroA.id, repo.quadroIdDoCartao(cartaoA.id))
        assertEquals(quadroA.id, repo.quadroIdDaSubtarefa(subA.id))
        assertEquals(quadroA.id, repo.quadroIdDoComentario(comA.id))
        assertEquals(quadroA.id, repo.quadroIdDoAnexo(anexoA.id))
        assertNull(repo.quadroIdDaColuna(9999))
        assertNull(repo.quadroIdDoCartao(9999))
        assertNull(repo.quadroIdDaSubtarefa(9999))
        assertNull(repo.quadroIdDoComentario(9999))
        assertNull(repo.quadroIdDoAnexo(9999))
    }

    @Test
    fun `adocao de orfaos so acontece com um unico usuario`() {
        val orfao = repo.criarQuadro("Órfão", "branco", "#0079bf")
        val idA = repoAuth.criarUsuarioEmail("a@exemplo.com", Senhas.hash("senha-boa-123"))!!
        // Único usuário do sistema (cenário legado): adota, uma vez só.
        assertEquals(1, repoAuth.adotarOrfaos(idA))
        assertEquals(0, repoAuth.adotarOrfaos(idA))
        assertTrue(repo.quadroPertenceA(orfao.id, idA))
    }

    @Test
    fun `adocao de orfaos nao entrega a ninguem com varios usuarios`() {
        val orfao = repo.criarQuadro("Órfão", "branco", "#0079bf")
        val idA = repoAuth.criarUsuarioEmail("a@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val idB = repoAuth.criarUsuarioEmail("b@exemplo.com", Senhas.hash("senha-boa-123"))!!
        // Com dois usuários, quem logar primeiro NÃO pega o órfão.
        assertEquals(0, repoAuth.adotarOrfaos(idA))
        assertEquals(0, repoAuth.adotarOrfaos(idB))
        assertFalse(repo.quadroPertenceA(orfao.id, idA))
        assertFalse(repo.quadroPertenceA(orfao.id, idB))
        // Quadros com dono também não são adotados por ninguém.
        val deA = repo.criarQuadroPara(idA, "De A", "branco", "#0079bf")
        assertEquals(0, repoAuth.adotarOrfaos(idB))
        assertTrue(repo.quadroPertenceA(deA.id, idA))
    }

    // ------------------------- Auth — utilidades -------------------------

    @Test
    fun `sintaxe de email aceita validos e rejeita invalidos`() {
        assertTrue(EmailUtil.sintaxeValida("ana@exemplo.com"))
        assertTrue(EmailUtil.sintaxeValida("a.b+tag@sub.exemplo.com.br"))
        assertFalse(EmailUtil.sintaxeValida("sem-arroba"))
        assertFalse(EmailUtil.sintaxeValida("a@b"))
        assertFalse(EmailUtil.sintaxeValida("a@.com"))
        assertFalse(EmailUtil.sintaxeValida("a b@c.com"))
        assertFalse(EmailUtil.sintaxeValida(""))
        assertFalse(EmailUtil.sintaxeValida("a@exemplo."))
    }

    @Test
    fun `rate limit bloqueia apos o teto e libera apos a janela`() {
        val limitador = LimitadorRate(banco)
        val chave = "teste-rate-${System.nanoTime()}"
        assertTrue(limitador.tentar(chave, 2, 60_000))
        assertTrue(limitador.tentar(chave, 2, 60_000))
        assertFalse(limitador.tentar(chave, 2, 60_000))
        // Janela curta: expira e libera de novo.
        val chaveCurta = "teste-rate-curto-${System.nanoTime()}"
        assertTrue(limitador.tentar(chaveCurta, 1, 1))
        Thread.sleep(5)
        assertTrue(limitador.tentar(chaveCurta, 1, 1))
    }

    @Test
    fun `rate limit e compartilhado entre instancias no mesmo banco`() {
        // Duas instâncias do limitador sobre o MESMO banco (como dois
        // containers da Vercel sobre o mesmo Postgres) enxergam o
        // mesmo contador: a segunda não ganha um balde novo.
        val primeira = LimitadorRate(banco)
        val segunda = LimitadorRate(banco)
        val chave = "teste-rate-2inst-${System.nanoTime()}"
        assertTrue(primeira.tentar(chave, 2, 60_000))
        assertTrue(segunda.tentar(chave, 2, 60_000))
        assertFalse(primeira.tentar(chave, 2, 60_000))
        assertFalse(segunda.tentar(chave, 2, 60_000))
    }

    @Test
    fun `rate limit expira linhas e o expurgo as remove`() {
        val limitador = LimitadorRate(banco)
        val chave = "teste-rate-expurgo-${System.nanoTime()}"
        assertTrue(limitador.tentar(chave, 1, 1))
        Thread.sleep(5)
        // A janela expirou: a próxima tentativa recomeça o contador...
        assertTrue(limitador.tentar(chave, 1, 1))
        // ...e o expurgo remove a linha quando a janela passa.
        limitador.expurgarExpirados(System.currentTimeMillis() + 60_000)
        banco.conexao.createStatement().use { stmt ->
            stmt.executeQuery("SELECT COUNT(*) FROM limites_rate WHERE chave = '$chave'").use { rs ->
                assertTrue(rs.next())
                assertEquals(0, rs.getInt(1))
            }
        }
    }

    @Test
    fun `rate limit atomico entre instancias simultaneas no mesmo arquivo`() {
        // Várias instâncias (conexões separadas, como containers da
        // Vercel) inserindo/incrementando a MESMA chave nova ao mesmo
        // tempo: nenhuma estoura a chave primária, nenhum incremento
        // se perde e exatamente o teto é permitido.
        val arquivo = File.createTempFile("fluxo-rate-", ".db")
        arquivo.delete()
        val bancos = (1..4).map { Banco(arquivo.absolutePath) }
        try {
            val chave = "teste-rate-concorrente"
            val teto = 20
            val permitidos = java.util.concurrent.atomic.AtomicInteger(0)
            val largada = java.util.concurrent.CountDownLatch(1)
            val threads = bancos.flatMap { b ->
                (1..10).map {
                    Thread {
                        largada.await()
                        if (LimitadorRate(b).tentar(chave, teto, 60_000)) {
                            permitidos.incrementAndGet()
                        }
                    }
                }
            }
            threads.forEach { it.start() }
            largada.countDown()
            threads.forEach { it.join(30_000) }
            assertEquals(teto, permitidos.get())
            bancos[0].conexao.createStatement().use { stmt ->
                stmt.executeQuery(
                    "SELECT contador FROM limites_rate WHERE chave = '$chave'"
                ).use { rs ->
                    assertTrue(rs.next())
                    assertEquals(40, rs.getInt(1))
                }
            }
        } finally {
            bancos.forEach { it.fechar() }
            arquivo.delete()
            File(arquivo.absolutePath + "-journal").delete()
            File(arquivo.absolutePath + "-wal").delete()
            File(arquivo.absolutePath + "-shm").delete()
        }
    }

    @Test
    fun `cota total de anexos por usuario bloqueia acima de 100 MiB`() {
        val dono = repoAuth.criarUsuarioEmail("dono@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val quadro = repo.criarQuadroPara(dono, "Q", "branco", "#0079bf")
        val cartaoId = repo.criarCartao(
            quadro.colunas[0].id, "C", "", "media", null, dono
        )!!.id
        // Semeia um anexo "grande" direto no banco (tamanho gravado
        // perto da cota, conteúdo pequeno): a cota soma `tamanho`.
        banco.conexao.prepareStatement(
            "INSERT INTO anexos (cartao_id, nome, tipo_mime, tamanho, conteudo, created_at) " +
                "VALUES (?, 'grande.bin', 'application/octet-stream', ?, ?, ?)"
        ).use { stmt ->
            stmt.setLong(1, cartaoId)
            stmt.setLong(2, Validacao.COTA_ANEXOS_USUARIO_BYTES - 10)
            stmt.setBytes(3, byteArrayOf(1))
            stmt.setLong(4, System.currentTimeMillis())
            stmt.executeUpdate()
        }
        assertEquals(
            Validacao.COTA_ANEXOS_USUARIO_BYTES - 10,
            repo.totalBytesAnexosUsuario(dono)
        )
        // 11 bytes estouram a cota: recusado com mensagem clara.
        val erro = assertThrows<IllegalStateException> {
            repo.criarAnexo(cartaoId, "a.txt", "text/plain", ByteArray(11), dono)
        }
        assertTrue(erro.message!!.contains("cota de anexos"))
        // 10 bytes cabem exatamente na cota.
        assertNotNull(repo.criarAnexo(cartaoId, "b.txt", "text/plain", ByteArray(10), dono))
        assertEquals(Validacao.COTA_ANEXOS_USUARIO_BYTES, repo.totalBytesAnexosUsuario(dono))
        // Outro usuário tem a cota dele, intacta.
        val outro = repoAuth.criarUsuarioEmail("outro@exemplo.com", Senhas.hash("senha-boa-123"))!!
        assertEquals(0, repo.totalBytesAnexosUsuario(outro))
    }

    @Test
    fun `transacao com conexao caida vira erro controlado e banco reabre`() {
        val arquivo = File.createTempFile("fluxo-tx-", ".db")
        arquivo.delete()
        val bancoArquivo = Banco(arquivo.absolutePath)
        try {
            // Fecha a conexão NO MEIO da transação (simula a queda):
            // o erro é controlado (BancoIndisponivelException), sem
            // commit numa conexão nova em autocommit.
            assertThrows<BancoIndisponivelException> {
                bancoArquivo.transacao {
                    bancoArquivo.fechar()
                    bancoArquivo.conexao.createStatement().use { stmt ->
                        stmt.executeUpdate(
                            "INSERT INTO quadros (nome, cor, created_at) VALUES ('X', '#0079bf', 1)"
                        )
                    }
                }
            }
            // A próxima operação reabre a conexão sozinha.
            assertTrue(bancoArquivo.ping())
            assertEquals(0, Repositorio(bancoArquivo).listarQuadros().size)
        } finally {
            bancoArquivo.fechar()
            arquivo.delete()
            File(arquivo.absolutePath + "-journal").delete()
            File(arquivo.absolutePath + "-wal").delete()
            File(arquivo.absolutePath + "-shm").delete()
        }
    }

    // ------------------------- Paginação -------------------------

    @Test
    fun `listar quadros pagina com limit e offset e conta o total`() {
        val usuarioId = 1L
        repeat(5) { i -> repo.criarQuadroPara(usuarioId, "Q$i", "branco", "#0079bf") }
        assertEquals(5, repo.contarQuadrosPorArquivado(false, usuarioId))
        val pagina1 = repo.listarQuadrosPara(usuarioId, limit = 2, offset = 0)
        assertEquals(listOf("Q0", "Q1"), pagina1.map { it.nome })
        val pagina2 = repo.listarQuadrosPara(usuarioId, limit = 2, offset = 2)
        assertEquals(listOf("Q2", "Q3"), pagina2.map { it.nome })
        val pagina3 = repo.listarQuadrosPara(usuarioId, limit = 2, offset = 4)
        assertEquals(listOf("Q4"), pagina3.map { it.nome })
        // Offset além do total: página vazia, sem erro.
        assertTrue(repo.listarQuadrosPara(usuarioId, limit = 2, offset = 10).isEmpty())
        // Sem parâmetros: o padrão devolve tudo (5 < 100).
        assertEquals(5, repo.listarQuadrosPara(usuarioId).size)
    }

    @Test
    fun `listar subtarefas comentarios e anexos paginam com total`() {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        val colunaId = quadro.colunas[0].id
        val cartao = repo.criarCartao(colunaId, "T", "", "media", null)!!
        repeat(5) { i -> repo.criarSubtarefa(cartao.id, "Passo $i") }
        repeat(3) { i -> repo.criarComentario(cartao.id, "C$i") }
        assertEquals(5, repo.contarSubtarefas(cartao.id))
        assertEquals(3, repo.contarComentarios(cartao.id))
        assertEquals(listOf("Passo 0", "Passo 1"), repo.listarSubtarefas(cartao.id, limit = 2, offset = 0)!!.map { it.titulo })
        assertEquals(listOf("Passo 2", "Passo 3", "Passo 4"), repo.listarSubtarefas(cartao.id, limit = 3, offset = 2)!!.map { it.titulo })
        assertEquals(listOf("C1", "C2"), repo.listarComentarios(cartao.id, limit = 2, offset = 1)!!.map { it.texto })
        // Cartão inexistente continua null, mesmo com paginação.
        assertNull(repo.listarSubtarefas(9999, limit = 2, offset = 0))
        assertNull(repo.listarComentarios(9999, limit = 2, offset = 0))
        assertNull(repo.listarAnexos(9999, limit = 2, offset = 0))
    }

    @Test
    fun `buscar quadro traz todas as colunas e cartoes em ordem`() {
        // Regressão do fim do N+1 (colunas → cartões numa só consulta):
        // 3 colunas × 3 cartões, com a ordem de posição preservada.
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        for (coluna in quadro.colunas) {
            repeat(3) { i -> repo.criarCartao(coluna.id, "C${coluna.posicao}-$i", "", "media", null) }
        }
        // Marca uma subtarefa para conferir as contagens do cartão.
        val primeiroCartao = repo.buscarQuadro(quadro.id)!!.colunas[0].cartoes[0]
        repo.criarSubtarefa(primeiroCartao.id, "Passo 1")
        val carregado = repo.buscarQuadro(quadro.id)!!
        assertEquals(3, carregado.colunas.size)
        for ((indice, coluna) in carregado.colunas.withIndex()) {
            assertEquals(3, coluna.cartoes.size)
            assertEquals((0..2).map { "C$indice-$it" }, coluna.cartoes.map { it.titulo })
            assertEquals(listOf(0, 1, 2), coluna.cartoes.map { it.posicao })
        }
        val comSub = carregado.colunas[0].cartoes[0]
        assertEquals(1, comSub.subtarefasTotal)
        assertEquals(0, comSub.subtarefasConcluidas)
        // Coluna vazia não some: o quadro novo tem 3 colunas.
        val vazio = repo.criarQuadro("V", "branco", "#0079bf")
        assertEquals(listOf(0, 0, 0), repo.buscarQuadro(vazio.id)!!.colunas.map { it.cartoes.size })
    }

    // ------------------------- Páginas legais -------------------------

    @Test
    fun `paginas legais existem com titulos e trechos-chave`() {
        val base = File("src/main/resources/static")
        val privacidade = File(base, "privacidade.html").readText()
        assertTrue(privacidade.contains("Política de Privacidade"))
        assertTrue(privacidade.contains("LGPD"))
        assertTrue(privacidade.contains("fluxo.oficial.app@gmail.com"))
        assertTrue(privacidade.contains("Voltar ao Fluxo"))
        // A política descreve a exclusão pelo botão em Configurações.
        assertTrue(privacidade.contains("Excluir conta"))
        // Checklist jurídico: cookies essenciais nomeados, sem
        // analytics/embeds e base legal. Redesign 2026-12-14: a foto
        // de fundo saiu de uso, então o crédito dela saiu da política.
        assertTrue(privacidade.contains("id=\"cookies\""))
        assertTrue(privacidade.contains("fluxo_sessao"))
        assertTrue(privacidade.contains("fluxo_oauth_state"))
        assertTrue(privacidade.contains("fluxo-cookies-aceito"))
        assertTrue(privacidade.contains("execução do contrato"))
        // Aceite registrado com data/hora e versão (v9), sem prometer
        // registro para contas anteriores ao campo.
        assertTrue(privacidade.contains("registramos a data e a hora do aceite"))
        assertTrue(privacidade.contains("aceite fica registrado com data, hora e versão aceita"))
        assertTrue(privacidade.contains("Contas criadas antes de esse registro existir"))
        assertFalse(privacidade.contains("foto de fundo"))
        assertFalse(privacidade.contains("token de sessão</strong> guardado no armazenamento local"))
        val termos = File(base, "termos.html").readText()
        assertTrue(termos.contains("Termos de Serviço"))
        assertTrue(termos.contains("fluxo.oficial.app@gmail.com"))
        assertTrue(termos.contains("Voltar ao Fluxo"))
        // Serviço gratuito: preço e reembolso explícitos, sem cobrança.
        assertTrue(termos.contains("gratuito"))
        assertTrue(termos.contains("reembolso"))
        assertTrue(termos.contains("5 MiB"))
        assertTrue(termos.contains("100 MiB"))
        // Rodapé da tela de login com os links legais e de cookies.
        val index = File(base, "index.html").readText()
        assertTrue(index.contains("href=\"/privacidade\""))
        assertTrue(index.contains("href=\"/termos\""))
        assertTrue(index.contains("href=\"/privacidade#cookies\""))
        // Consentimento obrigatório no cadastro e aviso de cookies.
        assertTrue(index.contains("id=\"cadastro-aceite\""))
        assertTrue(index.contains("id=\"aviso-cookies\""))
        assertTrue(index.contains("id=\"btn-aceitar-cookies\""))
    }

    @Test
    fun `arquivo de verificacao do Google tem conteudo exato`() {
        // Arquivo baixado no Google Search Console: o conteúdo é
        // exatamente uma linha, sem quebra de linha final. Qualquer
        // byte a mais ou a menos invalida a verificação do domínio.
        val arquivo = File("src/main/resources/static/googlea68731363b5e2388.html")
        assertEquals("google-site-verification: googlea68731363b5e2388.html", arquivo.readText())
    }

    // ------------------------- PWA -------------------------

    @Test
    fun `pwa manifest icones e service worker existem`() {
        val base = File("src/main/resources/static")
        // Manifesto: JSON válido com os campos do PWA.
        val manifesto = Json.parseToJsonElement(File(base, "manifest.json").readText()).jsonObject
        assertEquals("Fluxo — Quadro Kanban", manifesto["name"]!!.jsonPrimitive.content)
        assertEquals("Fluxo", manifesto["short_name"]!!.jsonPrimitive.content)
        assertEquals("standalone", manifesto["display"]!!.jsonPrimitive.content)
        assertEquals("/", manifesto["start_url"]!!.jsonPrimitive.content)
        val icones = manifesto["icons"]!!.jsonArray
        assertTrue(icones.any { it.jsonObject["sizes"]!!.jsonPrimitive.content == "192x192" })
        assertTrue(icones.any { it.jsonObject["sizes"]!!.jsonPrimitive.content == "512x512" })
        assertTrue(icones.any { it.jsonObject["purpose"]?.jsonPrimitive?.content == "maskable" })
        // Ícones: PNGs válidos com as dimensões exatas.
        val icone192 = ImageIO.read(File(base, "icon-192.png"))
        assertNotNull(icone192)
        assertEquals(192, icone192.width)
        assertEquals(192, icone192.height)
        val icone512 = ImageIO.read(File(base, "icon-512.png"))
        assertNotNull(icone512)
        assertEquals(512, icone512.width)
        assertEquals(512, icone512.height)
        // Service worker existe e o HTML referencia o manifesto.
        assertTrue(File(base, "sw.js").readText().contains("addEventListener(\"fetch\""))
        val index = File(base, "index.html").readText()
        assertTrue(index.contains("rel=\"manifest\" href=\"/manifest.json\""))
        assertTrue(index.contains("rel=\"apple-touch-icon\" href=\"/icon-192.png\""))
        assertTrue(index.contains("name=\"theme-color\""))
        assertTrue(File(base, "fluxo.js").readText().contains("navigator.serviceWorker.register(\"/sw.js\")"))
    }
}

