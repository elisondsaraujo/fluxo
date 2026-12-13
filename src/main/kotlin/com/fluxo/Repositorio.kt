package com.fluxo

import java.sql.PreparedStatement

/**
 * Regras de dados do Fluxo, sobre um [Banco].
 *
 * Posições são inteiros 0..n-1, contíguos, dentro da coluna (cartões)
 * ou do quadro (colunas). Toda reordenação/moção renumera as duas
 * listas afetadas dentro de uma transação — nunca sobra buraco nem
 * posição duplicada.
 */
class Repositorio(private val banco: Banco) {
    private val conn get() = banco.conexao

    private fun agora(): Long = System.currentTimeMillis()

    private fun <T> tx(bloco: () -> T): T = banco.transacao(bloco)

    // ------------------------------------------------------------------
    // Quadros
    // ------------------------------------------------------------------

    fun criarQuadro(nome: String, modelo: String, cor: String): QuadroCompleto {
        val colunasModelo = Modelos.colunasDo(modelo)
            ?: throw IllegalArgumentException("modelo desconhecido: $modelo")
        return tx {
            val quadroId = inserirQuadro(nome, cor)
            colunasModelo.forEachIndexed { indice, nomeColuna ->
                inserirColuna(quadroId, nomeColuna, indice)
            }
            buscarQuadro(quadroId)!!
        }
    }

    /** Cria o quadro já com dono (é o que as rotas autenticadas usam). */
    fun criarQuadroPara(usuarioId: Long, nome: String, modelo: String, cor: String): QuadroCompleto {
        val colunasModelo = Modelos.colunasDo(modelo)
            ?: throw IllegalArgumentException("modelo desconhecido: $modelo")
        return tx {
            val quadroId = inserirQuadroPara(usuarioId, nome, cor)
            colunasModelo.forEachIndexed { indice, nomeColuna ->
                inserirColuna(quadroId, nomeColuna, indice)
            }
            buscarQuadro(quadroId)!!
        }
    }

    private fun inserirQuadro(nome: String, cor: String): Long {
        conn.prepareStatement(
            "INSERT INTO quadros (nome, cor, created_at) VALUES (?, ?, ?)",
            PreparedStatement.RETURN_GENERATED_KEYS
        ).use { stmt ->
            stmt.setString(1, nome)
            stmt.setString(2, cor)
            stmt.setLong(3, agora())
            stmt.executeUpdate()
            stmt.generatedKeys.use { rs ->
                rs.next()
                return rs.getLong(1)
            }
        }
    }

    /** Mesmo insert, com o dono (quadros criados logado sempre têm dono). */
    private fun inserirQuadroPara(usuarioId: Long, nome: String, cor: String): Long {
        conn.prepareStatement(
            "INSERT INTO quadros (nome, cor, usuario_id, created_at) VALUES (?, ?, ?, ?)",
            PreparedStatement.RETURN_GENERATED_KEYS
        ).use { stmt ->
            stmt.setString(1, nome)
            stmt.setString(2, cor)
            stmt.setLong(3, usuarioId)
            stmt.setLong(4, agora())
            stmt.executeUpdate()
            stmt.generatedKeys.use { rs ->
                rs.next()
                return rs.getLong(1)
            }
        }
    }

    /**
     * Cópia do conteúdo de [origem] (colunas e cartões) para o quadro
     * [novoId]. Usado por [duplicarQuadro] e [duplicarQuadroPara].
     */
    private fun copiarConteudoQuadro(origem: QuadroCompleto, novoId: Long) {
        for (coluna in origem.colunas) {
            val novaColunaId = inserirColuna(novoId, coluna.nome, coluna.posicao)
            for (cartao in coluna.cartoes) {
                inserirCartao(
                    novaColunaId, cartao.titulo, cartao.descricao,
                    cartao.prioridade, cartao.dataLimite, cartao.posicao
                )
            }
        }
    }

    fun listarQuadros(): List<QuadroResumo> = listarQuadrosPorArquivado(false)

    /** Quadros ativos do usuário (o seletor só mostra os dele). */
    fun listarQuadrosPara(
        usuarioId: Long,
        limit: Int = Validacao.LIMITE_PADRAO_LISTA,
        offset: Int = 0
    ): List<QuadroResumo> =
        listarQuadrosPorArquivado(false, usuarioId, limit, offset)

    /** Quadros arquivados (não aparecem no seletor nem na lista ativa). */
    fun listarArquivados(): List<QuadroResumo> = listarQuadrosPorArquivado(true)

    /** Quadros arquivados do usuário. */
    fun listarArquivadosPara(
        usuarioId: Long,
        limit: Int = Validacao.LIMITE_PADRAO_LISTA,
        offset: Int = 0
    ): List<QuadroResumo> =
        listarQuadrosPorArquivado(true, usuarioId, limit, offset)

    /** Total de quadros (ativos ou arquivados) — para o `X-Total-Count` da paginação. */
    fun contarQuadrosPorArquivado(arquivado: Boolean, usuarioId: Long? = null): Int = synchronized(banco.trava) {
        val filtroDono = if (usuarioId == null) "" else " AND usuario_id = ?"
        conn.prepareStatement(
            "SELECT COUNT(*) FROM quadros WHERE arquivado = ?$filtroDono"
        ).use { stmt ->
            stmt.setInt(1, if (arquivado) 1 else 0)
            if (usuarioId != null) stmt.setLong(2, usuarioId)
            stmt.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

    private fun listarQuadrosPorArquivado(
        arquivado: Boolean,
        usuarioId: Long? = null,
        limit: Int = Validacao.LIMITE_PADRAO_LISTA,
        offset: Int = 0
    ): List<QuadroResumo> = synchronized(banco.trava) {
        val filtroDono = if (usuarioId == null) "" else " AND q.usuario_id = ?"
        conn.prepareStatement(
            """
            SELECT q.id, q.nome, q.cor, q.arquivado, q.created_at,
                   (SELECT COUNT(*) FROM cartoes c
                     JOIN colunas col ON col.id = c.coluna_id
                    WHERE col.quadro_id = q.id AND c.arquivado = 0) AS total
              FROM quadros q
             WHERE q.arquivado = ?$filtroDono
             ORDER BY q.created_at ASC, q.id ASC
             LIMIT ? OFFSET ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, if (arquivado) 1 else 0)
            var indice = 2
            if (usuarioId != null) stmt.setLong(indice++, usuarioId)
            stmt.setInt(indice++, limit)
            stmt.setInt(indice, offset)
            stmt.executeQuery().use { rs ->
                val lista = mutableListOf<QuadroResumo>()
                while (rs.next()) {
                    lista += QuadroResumo(
                        id = rs.getLong("id"),
                        nome = rs.getString("nome"),
                        cor = rs.getString("cor"),
                        arquivado = rs.getInt("arquivado") != 0,
                        createdAt = rs.getLong("created_at"),
                        totalCartoes = rs.getInt("total")
                    )
                }
                lista
            }
        }
    }

    fun buscarQuadro(id: Long): QuadroCompleto? = synchronized(banco.trava) {
        conn.prepareStatement("SELECT id, nome, cor, arquivado, created_at FROM quadros WHERE id = ?").use { stmt ->
            stmt.setLong(1, id)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                QuadroCompleto(
                    id = rs.getLong("id"),
                    nome = rs.getString("nome"),
                    cor = rs.getString("cor"),
                    arquivado = rs.getInt("arquivado") != 0,
                    createdAt = rs.getLong("created_at"),
                    colunas = listarColunasComCartoes(id)
                )
            }
        }
    }

    /** Busca o quadro só quando ele é do usuário (senão null, sem revelar que existe). */
    fun buscarQuadroPara(id: Long, usuarioId: Long): QuadroCompleto? {
        if (!quadroPertenceA(id, usuarioId)) return null
        return buscarQuadro(id)
    }

    /** O quadro [quadroId] é do usuário [usuarioId]? */
    fun quadroPertenceA(quadroId: Long, usuarioId: Long): Boolean = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT 1 FROM quadros WHERE id = ? AND usuario_id = ?"
        ).use { stmt ->
            stmt.setLong(1, quadroId)
            stmt.setLong(2, usuarioId)
            stmt.executeQuery().use { it.next() }
        }
    }

    /** Dono do quadro pela coluna (para checar a posse antes de mexer nela). */
    fun quadroIdDaColuna(colunaId: Long): Long? {
        conn.prepareStatement("SELECT quadro_id FROM colunas WHERE id = ?").use { stmt ->
            stmt.setLong(1, colunaId)
            stmt.executeQuery().use { rs ->
                return if (rs.next()) rs.getLong(1) else null
            }
        }
    }

    /** Dono do quadro pelo cartão. */
    fun quadroIdDoCartao(cartaoId: Long): Long? = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT col.quadro_id FROM cartoes c " +
                "JOIN colunas col ON col.id = c.coluna_id WHERE c.id = ?"
        ).use { stmt ->
            stmt.setLong(1, cartaoId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else rs.getLong(1)
            }
        }
    }

    /** Dono do quadro pela subtarefa. */
    fun quadroIdDaSubtarefa(subtarefaId: Long): Long? = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT col.quadro_id FROM subtarefas s " +
                "JOIN cartoes c ON c.id = s.cartao_id " +
                "JOIN colunas col ON col.id = c.coluna_id WHERE s.id = ?"
        ).use { stmt ->
            stmt.setLong(1, subtarefaId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else rs.getLong(1)
            }
        }
    }

    /** Dono do quadro pelo comentário. */
    fun quadroIdDoComentario(comentarioId: Long): Long? = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT col.quadro_id FROM comentarios cm " +
                "JOIN cartoes c ON c.id = cm.cartao_id " +
                "JOIN colunas col ON col.id = c.coluna_id WHERE cm.id = ?"
        ).use { stmt ->
            stmt.setLong(1, comentarioId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else rs.getLong(1)
            }
        }
    }

    /** Dono do quadro pelo anexo. */
    fun quadroIdDoAnexo(anexoId: Long): Long? = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT col.quadro_id FROM anexos a " +
                "JOIN cartoes c ON c.id = a.cartao_id " +
                "JOIN colunas col ON col.id = c.coluna_id WHERE a.id = ?"
        ).use { stmt ->
            stmt.setLong(1, anexoId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else rs.getLong(1)
            }
        }
    }

    /**
     * Defesa em profundidade (item 11 da auditoria): as rotas já
     * checam a posse antes de chamar o repositório, mas os métodos de
     * escrita aceitam um `usuarioId` opcional e impõem a posse de novo
     * — no SQL (`WHERE ... AND usuario_id = ?`) ou pela resolução de
     * dono já existente ([quadroIdDaColuna], [quadroIdDoCartao]...).
     * Com `usuarioId == null` (chamadas legadas/testes sem usuário) o
     * comportamento é o antigo, sem checagem. As rotas autenticadas
     * sempre passam o dono.
     */
    private fun pertenceAoUsuario(quadroId: Long?, usuarioId: Long?): Boolean =
        usuarioId == null || (quadroId != null && quadroPertenceA(quadroId, usuarioId))

    fun renomearQuadro(id: Long, nome: String?, cor: String?, arquivado: Boolean? = null, usuarioId: Long? = null): Boolean = tx {
        if (nome == null && cor == null && arquivado == null) {
            return@tx if (usuarioId == null) buscarQuadroExiste(id)
            else quadroPertenceA(id, usuarioId)
        }
        val partes = mutableListOf<String>()
        val valores = mutableListOf<Any>()
        if (nome != null) {
            partes += "nome = ?"
            valores += nome
        }
        if (cor != null) {
            partes += "cor = ?"
            valores += cor
        }
        if (arquivado != null) {
            partes += "arquivado = ?"
            valores += if (arquivado) 1 else 0
        }
        // Os nomes de coluna abaixo são LITERAIS FIXOS do código
        // ("nome", "cor", "arquivado") — nunca vêm da requisição.
        // Só os VALORES são parâmetros (?): nenhum nome de coluna ou
        // fragmento de SQL pode ser injetado por aqui.
        conn.prepareStatement(
            "UPDATE quadros SET ${partes.joinToString(", ")} WHERE id = ?" +
                if (usuarioId == null) "" else " AND usuario_id = ?"
        ).use { stmt ->
            valores.forEachIndexed { i, v ->
                when (v) {
                    is String -> stmt.setString(i + 1, v)
                    is Int -> stmt.setInt(i + 1, v)
                    else -> stmt.setString(i + 1, v.toString())
                }
            }
            stmt.setLong(valores.size + 1, id)
            if (usuarioId != null) stmt.setLong(valores.size + 2, usuarioId)
            stmt.executeUpdate() > 0
        }
    }

    /**
     * Cópia do quadro com o mesmo nome + " (cópia)", mesma cor,
     * mesmas colunas (ordem e nomes) e mesmos cartões (título,
     * descrição, prioridade, prazo e posição). Transação única:
     * ou copia tudo ou não copia nada.
     */
    fun duplicarQuadro(id: Long): QuadroCompleto? = tx {
        val origem = buscarQuadro(id) ?: return@tx null
        val novoId = inserirQuadro("${origem.nome} (cópia)", origem.cor)
        copiarConteudoQuadro(origem, novoId)
        buscarQuadro(novoId)
    }

    /** Duplica só quando o quadro é do usuário; a cópia já nasce com o mesmo dono. */
    fun duplicarQuadroPara(id: Long, usuarioId: Long): QuadroCompleto? = tx {
        val origem = buscarQuadroPara(id, usuarioId) ?: return@tx null
        val novoId = inserirQuadroPara(usuarioId, "${origem.nome} (cópia)", origem.cor)
        copiarConteudoQuadro(origem, novoId)
        buscarQuadro(novoId)
    }

    fun excluirQuadro(id: Long, usuarioId: Long? = null): Boolean = tx {
        conn.prepareStatement(
            "DELETE FROM quadros WHERE id = ?" +
                if (usuarioId == null) "" else " AND usuario_id = ?"
        ).use { stmt ->
            stmt.setLong(1, id)
            if (usuarioId != null) stmt.setLong(2, usuarioId)
            stmt.executeUpdate() > 0
        }
    }

    private fun buscarQuadroExiste(id: Long): Boolean = synchronized(banco.trava) {
        conn.prepareStatement("SELECT 1 FROM quadros WHERE id = ?").use { stmt ->
            stmt.setLong(1, id)
            stmt.executeQuery().use { it.next() }
        }
    }

    // ------------------------------------------------------------------
    // Colunas
    // ------------------------------------------------------------------

    private fun inserirColuna(quadroId: Long, nome: String, posicao: Int): Long {
        conn.prepareStatement(
            "INSERT INTO colunas (quadro_id, nome, posicao, created_at) VALUES (?, ?, ?, ?)",
            PreparedStatement.RETURN_GENERATED_KEYS
        ).use { stmt ->
            stmt.setLong(1, quadroId)
            stmt.setString(2, nome)
            stmt.setInt(3, posicao)
            stmt.setLong(4, agora())
            stmt.executeUpdate()
            stmt.generatedKeys.use { rs ->
                rs.next()
                return rs.getLong(1)
            }
        }
    }

    fun criarColuna(quadroId: Long, nome: String, usuarioId: Long? = null): ColunaResposta? {
        if (!buscarQuadroExiste(quadroId)) return null
        if (!pertenceAoUsuario(quadroId, usuarioId)) return null
        return tx {
            val posicao = contarColunas(quadroId)
            val id = inserirColuna(quadroId, nome, posicao)
            ColunaResposta(id, nome, posicao, emptyList())
        }
    }

    private fun contarColunas(quadroId: Long): Int {
        conn.prepareStatement("SELECT COUNT(*) FROM colunas WHERE quadro_id = ?").use { stmt ->
            stmt.setLong(1, quadroId)
            stmt.executeQuery().use { rs ->
                rs.next()
                return rs.getInt(1)
            }
        }
    }

    fun buscarColuna(id: Long): ColunaResposta? = synchronized(banco.trava) {
        conn.prepareStatement("SELECT id, quadro_id, nome, posicao FROM colunas WHERE id = ?").use { stmt ->
            stmt.setLong(1, id)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                ColunaResposta(
                    id = rs.getLong("id"),
                    nome = rs.getString("nome"),
                    posicao = rs.getInt("posicao"),
                    cartoes = listarCartoesDaColuna(id)
                )
            }
        }
    }

    /**
     * Colunas do quadro com os cartões — UMA só consulta para todos
     * os cartões do quadro (com as contagens de subtarefas): a versão
     * anterior fazia uma consulta por coluna (N+1) — com 5 colunas,
     * 5 idas ao banco por carregamento do quadro. Os cartões são
     * agrupados por coluna em memória, mantendo a ordem de colunas
     * e de cartões (posição, id).
     */
    private fun listarColunasComCartoes(quadroId: Long): List<ColunaResposta> {
        val cartoesPorColuna = mutableMapOf<Long, MutableList<CartaoResposta>>()
        conn.prepareStatement(
            """
            SELECT col.id AS coluna_id, c.id, c.titulo, c.descricao, c.prioridade, c.data_limite, c.posicao, c.created_at,
                   c.sinalizado, c.concluido, c.arquivado,
                   (SELECT COUNT(*) FROM subtarefas s WHERE s.cartao_id = c.id) AS sub_total,
                   (SELECT COUNT(*) FROM subtarefas s WHERE s.cartao_id = c.id AND s.concluida = 1) AS sub_feitas
              FROM cartoes c JOIN colunas col ON col.id = c.coluna_id
             WHERE col.quadro_id = ?
             ORDER BY col.posicao ASC, col.id ASC, c.posicao ASC, c.id ASC
            """.trimIndent()
        ).use { stmt ->
            stmt.setLong(1, quadroId)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val colunaId = rs.getLong("coluna_id")
                    val lista = cartoesPorColuna.getOrPut(colunaId) { mutableListOf() }
                    lista += mapearCartao(rs)
                }
            }
        }
        conn.prepareStatement(
            "SELECT id, nome, posicao FROM colunas WHERE quadro_id = ? ORDER BY posicao ASC, id ASC"
        ).use { stmt ->
            stmt.setLong(1, quadroId)
            stmt.executeQuery().use { rs ->
                val lista = mutableListOf<ColunaResposta>()
                while (rs.next()) {
                    val id = rs.getLong("id")
                    lista += ColunaResposta(
                        id = id,
                        nome = rs.getString("nome"),
                        posicao = rs.getInt("posicao"),
                        cartoes = cartoesPorColuna[id] ?: emptyList()
                    )
                }
                return lista
            }
        }
    }

    fun editarColuna(id: Long, nome: String?, posicao: Int?, usuarioId: Long? = null): Boolean {
        val coluna = buscarColuna(id) ?: return false
        if (!pertenceAoUsuario(quadroIdDaColuna(id), usuarioId)) return false
        return tx {
            if (nome != null) {
                conn.prepareStatement("UPDATE colunas SET nome = ? WHERE id = ?").use { stmt ->
                    stmt.setString(1, nome)
                    stmt.setLong(2, id)
                    stmt.executeUpdate()
                }
            }
            if (posicao != null) {
                val quadroId = quadroIdDaColuna(id) ?: return@tx false
                val ids = idsColunasDoQuadro(quadroId)
                val semEla = ids.filter { it != id }.toMutableList()
                val destino = posicao.coerceIn(0, semEla.size)
                semEla.add(destino, id)
                renumerarColunas(semEla)
            }
            true
        }
    }

    fun excluirColuna(id: Long, usuarioId: Long? = null): Boolean = tx {
        val quadroId = quadroIdDaColuna(id) ?: return@tx false
        if (!pertenceAoUsuario(quadroId, usuarioId)) return@tx false
        conn.prepareStatement("DELETE FROM colunas WHERE id = ?").use { stmt ->
            stmt.setLong(1, id)
            if (stmt.executeUpdate() == 0) return@tx false
        }
        renumerarColunas(idsColunasDoQuadro(quadroId))
        true
    }

    private fun idsColunasDoQuadro(quadroId: Long): List<Long> {
        conn.prepareStatement(
            "SELECT id FROM colunas WHERE quadro_id = ? ORDER BY posicao ASC, id ASC"
        ).use { stmt ->
            stmt.setLong(1, quadroId)
            stmt.executeQuery().use { rs ->
                val ids = mutableListOf<Long>()
                while (rs.next()) ids += rs.getLong(1)
                return ids
            }
        }
    }

    private fun renumerarColunas(idsEmOrdem: List<Long>) {
        conn.prepareStatement("UPDATE colunas SET posicao = ? WHERE id = ?").use { stmt ->
            idsEmOrdem.forEachIndexed { indice, id ->
                stmt.setInt(1, indice)
                stmt.setLong(2, id)
                stmt.executeUpdate()
            }
        }
    }

    // ------------------------------------------------------------------
    // Cartões
    // ------------------------------------------------------------------

    fun criarCartao(
        colunaId: Long,
        titulo: String,
        descricao: String,
        prioridade: String,
        dataLimite: String?,
        usuarioId: Long? = null
    ): CartaoResposta? {
        if (quadroIdDaColuna(colunaId) == null) return null
        if (!pertenceAoUsuario(quadroIdDaColuna(colunaId), usuarioId)) return null
        return tx {
            val posicao = contarCartoes(colunaId)
            val id = inserirCartao(colunaId, titulo, descricao, prioridade, dataLimite, posicao)
            CartaoResposta(id, titulo, descricao, prioridade, dataLimite, posicao, agora())
        }
    }

    private fun inserirCartao(
        colunaId: Long,
        titulo: String,
        descricao: String,
        prioridade: String,
        dataLimite: String?,
        posicao: Int
    ): Long {
        conn.prepareStatement(
            "INSERT INTO cartoes (coluna_id, titulo, descricao, prioridade, data_limite, posicao, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            PreparedStatement.RETURN_GENERATED_KEYS
        ).use { stmt ->
            stmt.setLong(1, colunaId)
            stmt.setString(2, titulo)
            stmt.setString(3, descricao)
            stmt.setString(4, prioridade)
            stmt.setString(5, dataLimite)
            stmt.setInt(6, posicao)
            stmt.setLong(7, agora())
            stmt.executeUpdate()
            stmt.generatedKeys.use { rs ->
                rs.next()
                return rs.getLong(1)
            }
        }
    }

    private fun contarCartoes(colunaId: Long): Int {
        conn.prepareStatement("SELECT COUNT(*) FROM cartoes WHERE coluna_id = ?").use { stmt ->
            stmt.setLong(1, colunaId)
            stmt.executeQuery().use { rs ->
                rs.next()
                return rs.getInt(1)
            }
        }
    }

    fun buscarCartao(id: Long): CartaoResposta? = synchronized(banco.trava) {
        conn.prepareStatement(
            """
            SELECT id, titulo, descricao, prioridade, data_limite, posicao, created_at,
                   sinalizado, concluido, arquivado,
                   (SELECT COUNT(*) FROM subtarefas s WHERE s.cartao_id = cartoes.id) AS sub_total,
                   (SELECT COUNT(*) FROM subtarefas s WHERE s.cartao_id = cartoes.id AND s.concluida = 1) AS sub_feitas
              FROM cartoes WHERE id = ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setLong(1, id)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                mapearCartao(rs)
            }
        }
    }

    /** Mapeia uma linha de `cartoes` (com as contagens de subtarefas) para a resposta. */
    private fun mapearCartao(rs: java.sql.ResultSet): CartaoResposta = CartaoResposta(
        id = rs.getLong("id"),
        titulo = rs.getString("titulo"),
        descricao = rs.getString("descricao"),
        prioridade = rs.getString("prioridade"),
        dataLimite = rs.getString("data_limite"),
        posicao = rs.getInt("posicao"),
        createdAt = rs.getLong("created_at"),
        subtarefasTotal = rs.getInt("sub_total"),
        subtarefasConcluidas = rs.getInt("sub_feitas"),
        sinalizado = rs.getInt("sinalizado") != 0,
        concluido = rs.getInt("concluido") != 0,
        arquivado = rs.getInt("arquivado") != 0
    )

    /** Detalhe completo do cartão: o cartão + subtarefas, comentários e anexos. */
    fun buscarCartaoDetalhe(id: Long): CartaoDetalhe? {
        val base = buscarCartao(id) ?: return null
        return CartaoDetalhe(
            id = base.id,
            titulo = base.titulo,
            descricao = base.descricao,
            prioridade = base.prioridade,
            dataLimite = base.dataLimite,
            posicao = base.posicao,
            createdAt = base.createdAt,
            subtarefas = listarSubtarefas(id) ?: emptyList(),
            comentarios = listarComentarios(id) ?: emptyList(),
            anexos = listarAnexos(id) ?: emptyList(),
            sinalizado = base.sinalizado,
            concluido = base.concluido,
            arquivado = base.arquivado
        )
    }

    private fun listarCartoesDaColuna(colunaId: Long): List<CartaoResposta> {
        conn.prepareStatement(
            """
            SELECT id, titulo, descricao, prioridade, data_limite, posicao, created_at,
                   sinalizado, concluido, arquivado,
                   (SELECT COUNT(*) FROM subtarefas s WHERE s.cartao_id = cartoes.id) AS sub_total,
                   (SELECT COUNT(*) FROM subtarefas s WHERE s.cartao_id = cartoes.id AND s.concluida = 1) AS sub_feitas
              FROM cartoes WHERE coluna_id = ? AND arquivado = 0 ORDER BY posicao ASC, id ASC
            """.trimIndent()
        ).use { stmt ->
            stmt.setLong(1, colunaId)
            stmt.executeQuery().use { rs ->
                val lista = mutableListOf<CartaoResposta>()
                while (rs.next()) lista += mapearCartao(rs)
                return lista
            }
        }
    }

    fun editarCartao(
        id: Long,
        titulo: String?,
        descricao: String?,
        prioridade: String?,
        dataLimite: String?,
        removerDataLimite: Boolean,
        usuarioId: Long? = null
    ): Boolean = tx {
        val atual = buscarCartao(id) ?: return@tx false
        if (!pertenceAoUsuario(quadroIdDoCartao(id), usuarioId)) return@tx false
        val partes = mutableListOf<String>()
        val valores = mutableListOf<Any?>()
        if (titulo != null) {
            partes += "titulo = ?"
            valores += titulo
        }
        if (descricao != null) {
            partes += "descricao = ?"
            valores += descricao
        }
        if (prioridade != null) {
            partes += "prioridade = ?"
            valores += prioridade
        }
        if (removerDataLimite) {
            partes += "data_limite = NULL"
        } else if (dataLimite != null) {
            partes += "data_limite = ?"
            valores += dataLimite
        }
        if (partes.isEmpty()) return@tx true
        // Os nomes de coluna abaixo são LITERAIS FIXOS do código
        // ("titulo", "descricao", "prioridade", "data_limite") — nunca
        // vêm da requisição. Só os VALORES são parâmetros (?).
        conn.prepareStatement("UPDATE cartoes SET ${partes.joinToString(", ")} WHERE id = ?").use { stmt ->
            valores.forEachIndexed { i, v -> stmt.setString(i + 1, v as String) }
            stmt.setLong(valores.size + 1, id)
            stmt.executeUpdate() > 0
        }
    }

    fun excluirCartao(id: Long, usuarioId: Long? = null): Boolean = tx {
        if (!pertenceAoUsuario(quadroIdDoCartao(id), usuarioId)) return@tx false
        val colunaId = colunaIdDoCartao(id) ?: return@tx false
        conn.prepareStatement("DELETE FROM cartoes WHERE id = ?").use { stmt ->
            stmt.setLong(1, id)
            if (stmt.executeUpdate() == 0) return@tx false
        }
        renumerarCartoes(colunaId, idsCartoesDaColuna(colunaId))
        true
    }

    /**
     * Estado do cartão (Fase 1, migração v8; referência Kan Do):
     * sinalizar, concluir e arquivar. Só os campos presentes mudam.
     * Arquivar esconde o cartão do quadro (ele volta por aqui, com
     * arquivado = false) e não apaga subtarefas, comentários nem
     * anexos. A posse é a mesma das outras escritas de cartão.
     */
    fun atualizarEstadoCartao(
        id: Long,
        sinalizado: Boolean?,
        concluido: Boolean?,
        arquivado: Boolean?,
        usuarioId: Long? = null
    ): Boolean = tx {
        if (sinalizado == null && concluido == null && arquivado == null) return@tx true
        if (!pertenceAoUsuario(quadroIdDoCartao(id), usuarioId)) return@tx false
        val partes = mutableListOf<String>()
        val valores = mutableListOf<Int>()
        if (sinalizado != null) {
            partes += "sinalizado = ?"
            valores += if (sinalizado) 1 else 0
        }
        if (concluido != null) {
            partes += "concluido = ?"
            valores += if (concluido) 1 else 0
        }
        if (arquivado != null) {
            partes += "arquivado = ?"
            valores += if (arquivado) 1 else 0
        }
        // Os nomes de coluna abaixo são LITERAIS FIXOS do código —
        // nunca vêm da requisição. Só os VALORES são parâmetros (?).
        conn.prepareStatement("UPDATE cartoes SET ${partes.joinToString(", ")} WHERE id = ?").use { stmt ->
            valores.forEachIndexed { i, v -> stmt.setInt(i + 1, v) }
            stmt.setLong(valores.size + 1, id)
            stmt.executeUpdate() > 0
        }
    }

    /** Cartões arquivados de um quadro (fora do quadro, com restauração). */
    fun listarCartoesArquivados(quadroId: Long, usuarioId: Long? = null): List<CartaoResposta>? =
        synchronized(banco.trava) {
            if (!pertenceAoUsuario(quadroId, usuarioId)) return null
            conn.prepareStatement(
                """
                SELECT c.id, c.titulo, c.descricao, c.prioridade, c.data_limite, c.posicao, c.created_at,
                       c.sinalizado, c.concluido, c.arquivado,
                       (SELECT COUNT(*) FROM subtarefas s WHERE s.cartao_id = c.id) AS sub_total,
                       (SELECT COUNT(*) FROM subtarefas s WHERE s.cartao_id = c.id AND s.concluida = 1) AS sub_feitas
                  FROM cartoes c JOIN colunas col ON col.id = c.coluna_id
                 WHERE col.quadro_id = ? AND c.arquivado = 1
                 ORDER BY c.created_at DESC, c.id DESC
                """.trimIndent()
            ).use { stmt ->
                stmt.setLong(1, quadroId)
                stmt.executeQuery().use { rs ->
                    val lista = mutableListOf<CartaoResposta>()
                    while (rs.next()) lista += mapearCartao(rs)
                    lista
                }
            }
        }

    private fun colunaIdDoCartao(cartaoId: Long): Long? {
        conn.prepareStatement("SELECT coluna_id FROM cartoes WHERE id = ?").use { stmt ->
            stmt.setLong(1, cartaoId)
            stmt.executeQuery().use { rs ->
                return if (rs.next()) rs.getLong(1) else null
            }
        }
    }

    private fun idsCartoesDaColuna(colunaId: Long): List<Long> {
        conn.prepareStatement(
            "SELECT id FROM cartoes WHERE coluna_id = ? ORDER BY posicao ASC, id ASC"
        ).use { stmt ->
            stmt.setLong(1, colunaId)
            stmt.executeQuery().use { rs ->
                val ids = mutableListOf<Long>()
                while (rs.next()) ids += rs.getLong(1)
                return ids
            }
        }
    }

    private fun renumerarCartoes(colunaId: Long, idsEmOrdem: List<Long>) {
        conn.prepareStatement("UPDATE cartoes SET coluna_id = ?, posicao = ? WHERE id = ?").use { stmt ->
            idsEmOrdem.forEachIndexed { indice, id ->
                stmt.setLong(1, colunaId)
                stmt.setInt(2, indice)
                stmt.setLong(3, id)
                stmt.executeUpdate()
            }
        }
    }

    /**
     * Move o cartão para [colunaDestinoId] na [posicao] (0 = topo).
     * Posição fora do intervalo é ajustada para o fim da coluna.
     * Renumera a coluna de origem e a de destino. Mesma coluna =
     * só reordena.
     */
    fun moverCartao(id: Long, colunaDestinoId: Long, posicao: Int, usuarioId: Long? = null): CartaoResposta? = tx {
        if (!pertenceAoUsuario(quadroIdDoCartao(id), usuarioId)) return@tx null
        if (!pertenceAoUsuario(quadroIdDaColuna(colunaDestinoId), usuarioId)) return@tx null
        val origemId = colunaIdDoCartao(id) ?: return@tx null
        if (quadroIdDaColuna(colunaDestinoId) == null) return@tx null
        val destinoIds = idsCartoesDaColuna(colunaDestinoId).filter { it != id }.toMutableList()
        val destino = posicao.coerceIn(0, destinoIds.size)
        destinoIds.add(destino, id)
        if (origemId != colunaDestinoId) {
            renumerarCartoes(origemId, idsCartoesDaColuna(origemId).filter { it != id })
        }
        renumerarCartoes(colunaDestinoId, destinoIds)
        buscarCartao(id)
    }

    // ------------------------------------------------------------------
    // Subtarefas (checklist do cartão)
    // ------------------------------------------------------------------

    fun listarSubtarefas(
        cartaoId: Long,
        limit: Int = Validacao.LIMITE_PADRAO_LISTA,
        offset: Int = 0
    ): List<SubtarefaResposta>? {
        if (colunaIdDoCartao(cartaoId) == null) return null
        return synchronized(banco.trava) {
            conn.prepareStatement(
                "SELECT id, titulo, concluida, posicao, created_at FROM subtarefas WHERE cartao_id = ? ORDER BY posicao ASC, id ASC LIMIT ? OFFSET ?"
            ).use { stmt ->
                stmt.setLong(1, cartaoId)
                stmt.setInt(2, limit)
                stmt.setInt(3, offset)
                stmt.executeQuery().use { rs ->
                    val lista = mutableListOf<SubtarefaResposta>()
                    while (rs.next()) lista += mapearSubtarefa(rs)
                    lista
                }
            }
        }
    }

    private fun mapearSubtarefa(rs: java.sql.ResultSet): SubtarefaResposta = SubtarefaResposta(
        id = rs.getLong("id"),
        titulo = rs.getString("titulo"),
        concluida = rs.getInt("concluida") != 0,
        posicao = rs.getInt("posicao"),
        createdAt = rs.getLong("created_at")
    )

    private fun buscarSubtarefa(id: Long): SubtarefaResposta? = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT id, titulo, concluida, posicao, created_at FROM subtarefas WHERE id = ?"
        ).use { stmt ->
            stmt.setLong(1, id)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else mapearSubtarefa(rs)
            }
        }
    }

    fun criarSubtarefa(cartaoId: Long, titulo: String, usuarioId: Long? = null): SubtarefaResposta? {
        if (colunaIdDoCartao(cartaoId) == null) return null
        if (!pertenceAoUsuario(quadroIdDoCartao(cartaoId), usuarioId)) return null
        return tx {
            val posicao = contarSubtarefas(cartaoId)
            val id = inserirSubtarefa(cartaoId, titulo, posicao)
            SubtarefaResposta(id, titulo, false, posicao, agora())
        }
    }

    private fun inserirSubtarefa(cartaoId: Long, titulo: String, posicao: Int): Long {
        conn.prepareStatement(
            "INSERT INTO subtarefas (cartao_id, titulo, concluida, posicao, created_at) VALUES (?, ?, 0, ?, ?)",
            PreparedStatement.RETURN_GENERATED_KEYS
        ).use { stmt ->
            stmt.setLong(1, cartaoId)
            stmt.setString(2, titulo)
            stmt.setInt(3, posicao)
            stmt.setLong(4, agora())
            stmt.executeUpdate()
            stmt.generatedKeys.use { rs ->
                rs.next()
                return rs.getLong(1)
            }
        }
    }

    /** Total de subtarefas do cartão — para o `X-Total-Count` da paginação. */
    fun contarSubtarefas(cartaoId: Long): Int {
        conn.prepareStatement("SELECT COUNT(*) FROM subtarefas WHERE cartao_id = ?").use { stmt ->
            stmt.setLong(1, cartaoId)
            stmt.executeQuery().use { rs ->
                rs.next()
                return rs.getInt(1)
            }
        }
    }

    fun editarSubtarefa(id: Long, titulo: String?, concluida: Boolean?, posicao: Int?, usuarioId: Long? = null): Boolean {
        if (buscarSubtarefa(id) == null) return false
        if (!pertenceAoUsuario(quadroIdDaSubtarefa(id), usuarioId)) return false
        return tx {
            if (titulo != null || concluida != null) {
                // Os nomes de coluna abaixo são LITERAIS FIXOS do
                // código ("titulo", "concluida") — nunca vêm da
                // requisição. Só os VALORES são parâmetros (?).
                val partes = mutableListOf<String>()
                val valores = mutableListOf<Any>()
                if (titulo != null) {
                    partes += "titulo = ?"
                    valores += titulo
                }
                if (concluida != null) {
                    partes += "concluida = ?"
                    valores += if (concluida) 1 else 0
                }
                conn.prepareStatement("UPDATE subtarefas SET ${partes.joinToString(", ")} WHERE id = ?").use { stmt ->
                    valores.forEachIndexed { i, v ->
                        when (v) {
                            is String -> stmt.setString(i + 1, v)
                            is Int -> stmt.setInt(i + 1, v)
                        }
                    }
                    stmt.setLong(valores.size + 1, id)
                    stmt.executeUpdate()
                }
            }
            if (posicao != null) {
                val cartaoId = cartaoIdDaSubtarefa(id) ?: return@tx false
                val ids = idsSubtarefasDoCartao(cartaoId)
                val semEla = ids.filter { it != id }.toMutableList()
                val destino = posicao.coerceIn(0, semEla.size)
                semEla.add(destino, id)
                renumerarSubtarefas(semEla)
            }
            true
        }
    }

    /** Inverte o estado de concluída e devolve a subtarefa atualizada. */
    fun alternarSubtarefa(id: Long, usuarioId: Long? = null): SubtarefaResposta? = tx {
        if (!pertenceAoUsuario(quadroIdDaSubtarefa(id), usuarioId)) return@tx null
        val atual = buscarSubtarefa(id) ?: return@tx null
        conn.prepareStatement("UPDATE subtarefas SET concluida = ? WHERE id = ?").use { stmt ->
            stmt.setInt(1, if (atual.concluida) 0 else 1)
            stmt.setLong(2, id)
            stmt.executeUpdate()
        }
        atual.copy(concluida = !atual.concluida)
    }

    fun excluirSubtarefa(id: Long, usuarioId: Long? = null): Boolean = tx {
        if (!pertenceAoUsuario(quadroIdDaSubtarefa(id), usuarioId)) return@tx false
        val cartaoId = cartaoIdDaSubtarefa(id) ?: return@tx false
        conn.prepareStatement("DELETE FROM subtarefas WHERE id = ?").use { stmt ->
            stmt.setLong(1, id)
            if (stmt.executeUpdate() == 0) return@tx false
        }
        renumerarSubtarefas(idsSubtarefasDoCartao(cartaoId))
        true
    }

    private fun cartaoIdDaSubtarefa(subtarefaId: Long): Long? {
        conn.prepareStatement("SELECT cartao_id FROM subtarefas WHERE id = ?").use { stmt ->
            stmt.setLong(1, subtarefaId)
            stmt.executeQuery().use { rs ->
                return if (rs.next()) rs.getLong(1) else null
            }
        }
    }

    private fun idsSubtarefasDoCartao(cartaoId: Long): List<Long> {
        conn.prepareStatement(
            "SELECT id FROM subtarefas WHERE cartao_id = ? ORDER BY posicao ASC, id ASC"
        ).use { stmt ->
            stmt.setLong(1, cartaoId)
            stmt.executeQuery().use { rs ->
                val ids = mutableListOf<Long>()
                while (rs.next()) ids += rs.getLong(1)
                return ids
            }
        }
    }

    private fun renumerarSubtarefas(idsEmOrdem: List<Long>) {
        conn.prepareStatement("UPDATE subtarefas SET posicao = ? WHERE id = ?").use { stmt ->
            idsEmOrdem.forEachIndexed { indice, id ->
                stmt.setInt(1, indice)
                stmt.setLong(2, id)
                stmt.executeUpdate()
            }
        }
    }

    // ------------------------------------------------------------------
    // Comentários
    // ------------------------------------------------------------------

    fun listarComentarios(
        cartaoId: Long,
        limit: Int = Validacao.LIMITE_PADRAO_LISTA,
        offset: Int = 0
    ): List<ComentarioResposta>? {
        if (colunaIdDoCartao(cartaoId) == null) return null
        return synchronized(banco.trava) {
            conn.prepareStatement(
                "SELECT id, texto, created_at FROM comentarios WHERE cartao_id = ? ORDER BY created_at ASC, id ASC LIMIT ? OFFSET ?"
            ).use { stmt ->
                stmt.setLong(1, cartaoId)
                stmt.setInt(2, limit)
                stmt.setInt(3, offset)
                stmt.executeQuery().use { rs ->
                    val lista = mutableListOf<ComentarioResposta>()
                    while (rs.next()) {
                        lista += ComentarioResposta(
                            id = rs.getLong("id"),
                            texto = rs.getString("texto"),
                            createdAt = rs.getLong("created_at")
                        )
                    }
                    lista
                }
            }
        }
    }

    /** Total de comentários do cartão — para o `X-Total-Count` da paginação. */
    fun contarComentarios(cartaoId: Long): Int {
        conn.prepareStatement("SELECT COUNT(*) FROM comentarios WHERE cartao_id = ?").use { stmt ->
            stmt.setLong(1, cartaoId)
            stmt.executeQuery().use { rs ->
                rs.next()
                return rs.getInt(1)
            }
        }
    }

    fun criarComentario(cartaoId: Long, texto: String, usuarioId: Long? = null): ComentarioResposta? {
        if (colunaIdDoCartao(cartaoId) == null) return null
        if (!pertenceAoUsuario(quadroIdDoCartao(cartaoId), usuarioId)) return null
        return tx {
            conn.prepareStatement(
                "INSERT INTO comentarios (cartao_id, texto, created_at) VALUES (?, ?, ?)",
                PreparedStatement.RETURN_GENERATED_KEYS
            ).use { stmt ->
                stmt.setLong(1, cartaoId)
                stmt.setString(2, texto)
                stmt.setLong(3, agora())
                stmt.executeUpdate()
                stmt.generatedKeys.use { rs ->
                    rs.next()
                    ComentarioResposta(rs.getLong(1), texto, agora())
                }
            }
        }
    }

    fun excluirComentario(id: Long, usuarioId: Long? = null): Boolean = tx {
        if (!pertenceAoUsuario(quadroIdDoComentario(id), usuarioId)) return@tx false
        conn.prepareStatement("DELETE FROM comentarios WHERE id = ?").use { stmt ->
            stmt.setLong(1, id)
            stmt.executeUpdate() > 0
        }
    }

    // ------------------------------------------------------------------
    // Anexos (conteúdo guardado no banco — a Vercel não tem disco)
    // ------------------------------------------------------------------

    fun contarAnexos(cartaoId: Long): Int {
        conn.prepareStatement("SELECT COUNT(*) FROM anexos WHERE cartao_id = ?").use { stmt ->
            stmt.setLong(1, cartaoId)
            stmt.executeQuery().use { rs ->
                rs.next()
                return rs.getInt(1)
            }
        }
    }

    /** Total de bytes de anexos de todos os quadros do usuário. */
    fun totalBytesAnexosUsuario(usuarioId: Long): Long = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT COALESCE(SUM(a.tamanho), 0) FROM anexos a " +
                "JOIN cartoes c ON c.id = a.cartao_id " +
                "JOIN colunas col ON col.id = c.coluna_id " +
                "JOIN quadros q ON q.id = col.quadro_id " +
                "WHERE q.usuario_id = ?"
        ).use { stmt ->
            stmt.setLong(1, usuarioId)
            stmt.executeQuery().use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }
    }

    /** Dono do quadro do cartão (null = quadro órfão/legado). */
    private fun donoDoCartao(cartaoId: Long): Long? {
        conn.prepareStatement(
            "SELECT q.usuario_id FROM cartoes c " +
                "JOIN colunas col ON col.id = c.coluna_id " +
                "JOIN quadros q ON q.id = col.quadro_id WHERE c.id = ?"
        ).use { stmt ->
            stmt.setLong(1, cartaoId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                val dono = rs.getLong(1)
                return if (rs.wasNull()) null else dono
            }
        }
    }

    fun listarAnexos(
        cartaoId: Long,
        limit: Int = Validacao.LIMITE_PADRAO_LISTA,
        offset: Int = 0
    ): List<AnexoResposta>? {
        if (colunaIdDoCartao(cartaoId) == null) return null
        return synchronized(banco.trava) {
            conn.prepareStatement(
                "SELECT id, nome, tipo_mime, tamanho, created_at FROM anexos WHERE cartao_id = ? ORDER BY created_at ASC, id ASC LIMIT ? OFFSET ?"
            ).use { stmt ->
                stmt.setLong(1, cartaoId)
                stmt.setInt(2, limit)
                stmt.setInt(3, offset)
                stmt.executeQuery().use { rs ->
                    val lista = mutableListOf<AnexoResposta>()
                    while (rs.next()) {
                        lista += AnexoResposta(
                            id = rs.getLong("id"),
                            nome = rs.getString("nome"),
                            tipoMime = rs.getString("tipo_mime"),
                            tamanho = rs.getLong("tamanho"),
                            createdAt = rs.getLong("created_at")
                        )
                    }
                    lista
                }
            }
        }
    }

    fun criarAnexo(
        cartaoId: Long,
        nome: String,
        tipoMime: String,
        conteudo: ByteArray,
        usuarioId: Long? = null
    ): AnexoResposta? {
        if (colunaIdDoCartao(cartaoId) == null) return null
        if (!pertenceAoUsuario(quadroIdDoCartao(cartaoId), usuarioId)) return null
        return tx {
            if (contarAnexos(cartaoId) >= Validacao.MAX_ANEXOS_POR_CARTAO) {
                throw IllegalStateException(
                    "máximo de ${Validacao.MAX_ANEXOS_POR_CARTAO} anexos por cartão atingido"
                )
            }
            // Cota total por usuário (ver Validacao.COTA_ANEXOS_USUARIO_BYTES):
            // checada dentro da transação, antes de gravar. O UPDATE
            // sem efeito na linha do usuário trava a linha (Postgres)
            // / o escritor (SQLite) até o commit, então dois uploads
            // simultâneos do mesmo usuário em instâncias diferentes
            // não furam a cota juntos. Quadro órfão sem dono não tem
            // cota (legado; as rotas autenticadas sempre têm dono).
            val dono = usuarioId ?: donoDoCartao(cartaoId)
            if (dono != null) {
                conn.prepareStatement(
                    "UPDATE usuarios SET email = email WHERE id = ?"
                ).use { stmt ->
                    stmt.setLong(1, dono)
                    stmt.executeUpdate()
                }
                val totalAtual = totalBytesAnexosUsuario(dono)
                if (totalAtual + conteudo.size > Validacao.COTA_ANEXOS_USUARIO_BYTES) {
                    throw IllegalStateException(
                        "cota de anexos da conta atingida (100 MiB). " +
                            "Exclua anexos antigos para enviar novos."
                    )
                }
            }
            conn.prepareStatement(
                "INSERT INTO anexos (cartao_id, nome, tipo_mime, tamanho, conteudo, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                PreparedStatement.RETURN_GENERATED_KEYS
            ).use { stmt ->
                stmt.setLong(1, cartaoId)
                stmt.setString(2, nome)
                stmt.setString(3, tipoMime)
                stmt.setLong(4, conteudo.size.toLong())
                stmt.setBytes(5, conteudo)
                stmt.setLong(6, agora())
                stmt.executeUpdate()
                stmt.generatedKeys.use { rs ->
                    rs.next()
                    AnexoResposta(rs.getLong(1), nome, tipoMime, conteudo.size.toLong(), agora())
                }
            }
        }
    }

    fun buscarAnexo(id: Long): AnexoComConteudo? = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT id, nome, tipo_mime, tamanho, conteudo FROM anexos WHERE id = ?"
        ).use { stmt ->
            stmt.setLong(1, id)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                AnexoComConteudo(
                    id = rs.getLong("id"),
                    nome = rs.getString("nome"),
                    tipoMime = rs.getString("tipo_mime"),
                    tamanho = rs.getLong("tamanho"),
                    conteudo = rs.getBytes("conteudo") ?: ByteArray(0)
                )
            }
        }
    }

    fun excluirAnexo(id: Long, usuarioId: Long? = null): Boolean = tx {
        if (!pertenceAoUsuario(quadroIdDoAnexo(id), usuarioId)) return@tx false
        conn.prepareStatement("DELETE FROM anexos WHERE id = ?").use { stmt ->
            stmt.setLong(1, id)
            stmt.executeUpdate() > 0
        }
    }
}
