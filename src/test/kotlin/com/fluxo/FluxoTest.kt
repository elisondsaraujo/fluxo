package com.fluxo

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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
    fun `migracao cria tabelas e marca user_version 1`() {
        assertTrue(banco.ping())
        banco.conexao.createStatement().use { stmt ->
            stmt.executeQuery("PRAGMA user_version").use { rs ->
                assertTrue(rs.next())
                assertEquals(1, rs.getInt(1))
            }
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
}
