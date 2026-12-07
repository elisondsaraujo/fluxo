package com.fluxo

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Mesmas regras do FluxoTest, contra o caminho Postgres — aqui
 * exercitado com o H2 em modo PostgreSQL (sem servidor Postgres
 * nesta VM). Cobre o que muda de dialeto: DDL (identidade,
 * índices, cascata), a tabela `meta` de versão e a conversão de
 * `DATABASE_URL`. O resto do SQL é compartilhado com o SQLite e
 * já é coberto pelo FluxoTest.
 */
class FluxoPostgresTest {
    private lateinit var banco: Banco
    private lateinit var repo: Repositorio

    @BeforeEach
    fun setup() {
        // Um banco em memória por teste (o UUID isola os testes).
        val url = "jdbc:h2:mem:fluxo_pg_${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"
        banco = Banco.postgres(url)
        repo = Repositorio(banco)
    }

    @AfterEach
    fun fechar() {
        banco.fechar()
    }

    @Test
    fun `migracao postgres cria tabelas e marca versao 1 em meta`() {
        assertTrue(banco.ping())
        assertEquals(ModoBanco.POSTGRES, banco.modo)
        banco.conexao.createStatement().use { stmt ->
            stmt.executeQuery("SELECT valor FROM meta WHERE chave = 'versao'").use { rs ->
                assertTrue(rs.next())
                assertEquals("1", rs.getString(1))
            }
        }
    }

    @Test
    fun `criar quadro branco postgres vem com 3 colunas e nenhum cartao`() {
        val quadro = repo.criarQuadro("Lançamento", "branco", "#0079bf")
        assertEquals("Lançamento", quadro.nome)
        assertEquals(listOf("A fazer", "Em andamento", "Concluído"), quadro.colunas.map { it.nome })
        assertEquals(listOf(0, 1, 2), quadro.colunas.map { it.posicao })
        assertTrue(quadro.colunas.all { it.cartoes.isEmpty() })
    }

    @Test
    fun `criar quadro consultorio postgres vem com 5 colunas`() {
        val quadro = repo.criarQuadro("Clínica", "consultorio", "#519839")
        assertEquals(
            listOf("Agendado", "Triagem", "Em consulta", "Concluído", "Cancelado"),
            quadro.colunas.map { it.nome }
        )
    }

    @Test
    fun `cartao crud e mover entre colunas no postgres`() {
        val quadro = repo.criarQuadro("Q", "branco", "#0079bf")
        val origem = quadro.colunas[0].id
        val destino = quadro.colunas[1].id
        val cartao = repo.criarCartao(origem, "Tarefa", "desc", "alta", "2026-12-20")!!
        assertEquals("2026-12-20", cartao.dataLimite)
        assertTrue(repo.editarCartao(cartao.id, "Tarefa 2", null, null, null, false))
        val movido = repo.moverCartao(cartao.id, destino, 0)!!
        assertEquals(0, movido.posicao)
        assertEquals(listOf(cartao.id), repo.buscarColuna(destino)!!.cartoes.map { it.id })
        assertTrue(repo.buscarColuna(origem)!!.cartoes.isEmpty())
        assertTrue(repo.excluirCartao(cartao.id))
        assertNull(repo.buscarCartao(cartao.id))
    }

    @Test
    fun `excluir quadro postgres apaga colunas e cartoes em cascata`() {
        val quadro = repo.criarQuadro("Apagar", "branco", "#0079bf")
        val cartao = repo.criarCartao(quadro.colunas[0].id, "T1", "", "media", null)!!
        assertTrue(repo.excluirQuadro(quadro.id))
        assertNull(repo.buscarQuadro(quadro.id))
        assertNull(repo.buscarCartao(cartao.id))
    }

    @Test
    fun `posicoes continuam contiguas no postgres apos varias operacoes`() {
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
        assertEquals(listOf(ids[0], ids[4]), repo.buscarColuna(triagem)!!.cartoes.map { it.id })
    }

    // ------------------------- DATABASE_URL -------------------------

    @Test
    fun `converterDatabaseUrl aceita postgres e jdbc postgresql`() {
        assertEquals(
            ConfigBanco.Postgres(
                "jdbc:postgresql://host:5432/neondb?sslmode=require&prepareThreshold=0",
                "usuario", "senha"
            ),
            Banco.converterDatabaseUrl("postgres://usuario:senha@host:5432/neondb?sslmode=require")
        )
        assertEquals(
            ConfigBanco.Postgres("jdbc:postgresql://host:5432/db?prepareThreshold=0"),
            Banco.converterDatabaseUrl("jdbc:postgresql://host:5432/db")
        )
        // Sem query string, o parâmetro entra com ?.
        assertEquals(
            ConfigBanco.Postgres("jdbc:postgresql://host:5432/db?prepareThreshold=0"),
            Banco.converterDatabaseUrl("postgres://host:5432/db")
        )
        // A integração Neon da Vercel injeta a URL com o esquema
        // postgresql:// (formato padrão do Neon).
        assertEquals(
            ConfigBanco.Postgres(
                "jdbc:postgresql://ep-exemplo.us-east-2.aws.neon.tech/neondb?sslmode=require&prepareThreshold=0",
                "usuario", "senha"
            ),
            Banco.converterDatabaseUrl("postgresql://usuario:senha@ep-exemplo.us-east-2.aws.neon.tech/neondb?sslmode=require")
        )
    }

    @Test
    fun `converterDatabaseUrl tira credenciais com caracteres especiais da URL`() {
        // Senha com @ ? & # / : o driver JDBC 42.7.4 rejeita a URL
        // quando as credenciais vão embutidas (lê senha@host como
        // porta). Via Properties a senha chega intacta.
        val config = Banco.converterDatabaseUrl(
            "postgresql://neondb_owner:p@ss?x&y#z/w:1@ep-exemplo.us-east-2.aws.neon.tech/neondb?channel_binding=require&sslmode=require"
        )!!
        assertEquals(
            "jdbc:postgresql://ep-exemplo.us-east-2.aws.neon.tech/neondb?channel_binding=require&sslmode=require&prepareThreshold=0",
            config.jdbcUrl
        )
        assertEquals("neondb_owner", config.usuario)
        assertEquals("p@ss?x&y#z/w:1", config.senha)
        // Escapes %XX são decodificados; '+' é preservado.
        val codificada = Banco.converterDatabaseUrl(
            "postgresql://usuario:p%40ss%3Ax+y%2Fz@host:5432/db"
        )!!
        assertEquals("usuario", codificada.usuario)
        assertEquals("p@ss:x+y/z", codificada.senha)
    }

    @Test
    fun `banco postgres conecta com usuario e senha por Properties`() {
        // Prova o caminho que a produção usa: credenciais fora da URL.
        val url = "jdbc:h2:mem:fluxo_pg_props_${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"
        val comCredenciais = Banco(ConfigBanco.Postgres(url, "sa", ""))
        try {
            assertTrue(comCredenciais.ping())
            assertEquals(ModoBanco.POSTGRES, comCredenciais.modo)
        } finally {
            comCredenciais.fechar()
        }
    }

    @Test
    fun `converterDatabaseUrl preserva prepareThreshold ja definido`() {
        val url = "postgres://host:5432/db?sslmode=require&prepareThreshold=0"
        assertEquals(
            ConfigBanco.Postgres("jdbc:postgresql://host:5432/db?sslmode=require&prepareThreshold=0"),
            Banco.converterDatabaseUrl(url)
        )
    }

    @Test
    fun `converterDatabaseUrl aceita qualquer jdbc para teste local`() {
        val h2 = "jdbc:h2:mem:teste;MODE=PostgreSQL"
        assertEquals(ConfigBanco.Postgres(h2), Banco.converterDatabaseUrl(h2))
    }

    @Test
    fun `converterDatabaseUrl ausente ou em branco retorna null`() {
        assertNull(Banco.converterDatabaseUrl(null))
        assertNull(Banco.converterDatabaseUrl(""))
        assertNull(Banco.converterDatabaseUrl("   "))
    }

    @Test
    fun `converterDatabaseUrl invalida falha em vez de cair para sqlite`() {
        // DATABASE_URL inválida não pode cair silenciosamente para o
        // SQLite efêmero: o boot deve falhar com mensagem clara.
        // (Banco.criar() lê a variável de ambiente, então a conversão
        // é testada diretamente aqui.)
        assertThrows<IllegalArgumentException> {
            Banco.converterDatabaseUrl("mysql://host/db")
        }
    }

    @Test
    fun `criar sem DATABASE_URL continua no sqlite local`() {
        // O teste roda sem DATABASE_URL no ambiente: o modo é SQLite.
        // (Se a variável existir no ambiente, este teste falha de
        // propósito — é o comportamento documentado: ela manda.)
        val b = Banco.criar()
        try {
            assertEquals(ModoBanco.SQLITE, b.modo)
            assertTrue(b.ping())
        } finally {
            b.fechar()
        }
    }

    @Test
    fun `descricao nunca expoe a url do banco`() {
        assertEquals("postgres (DATABASE_URL)", banco.descricao())
        val sqlite = Banco(":memory:")
        try {
            assertEquals("sqlite::memory:", sqlite.descricao())
        } finally {
            sqlite.fechar()
        }
        assertFalse(banco.descricao().contains("h2"))
    }
}
