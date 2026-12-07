package com.fluxo

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FluxoTest {
    private lateinit var banco: Banco
    private lateinit var repo: Repositorio

    @BeforeEach
    fun setup() {
        banco = Banco(":memory:")
        repo = Repositorio(banco)
    }

    @AfterEach
    fun fechar() {
        banco.fechar()
    }

    // ------------------------- Banco / migração -------------------------

    @Test
    fun `migracao cria tabelas e marca user_version 3`() {
        assertTrue(banco.ping())
        banco.conexao.createStatement().use { stmt ->
            stmt.executeQuery("PRAGMA user_version").use { rs ->
                assertTrue(rs.next())
                assertEquals(3, rs.getInt(1))
            }
            stmt.executeQuery(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' " +
                    "AND name IN ('subtarefas', 'comentarios', 'anexos')"
            ).use { rs ->
                assertTrue(rs.next())
                assertEquals(3, rs.getInt(1))
            }
        }
    }

    @Test
    fun `migracao v1 para v3 adiciona arquivado e tabelas de tarefas sem perder dados`() {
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
                        assertEquals(3, rs.getInt(1))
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
    fun `migracao v2 para v3 cria tabelas de tarefas sem perder dados`() {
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
                        assertEquals(3, rs.getInt(1))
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
}
