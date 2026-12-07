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

    private fun <T> tx(bloco: () -> T): T {
        synchronized(banco.trava) {
            val autoCommitAntes = conn.autoCommit
            conn.autoCommit = false
            try {
                val resultado = bloco()
                conn.commit()
                return resultado
            } catch (e: Exception) {
                conn.rollback()
                throw e
            } finally {
                conn.autoCommit = autoCommitAntes
            }
        }
    }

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

    fun listarQuadros(): List<QuadroResumo> = listarQuadrosPorArquivado(false)

    /** Quadros arquivados (não aparecem no seletor nem na lista ativa). */
    fun listarArquivados(): List<QuadroResumo> = listarQuadrosPorArquivado(true)

    private fun listarQuadrosPorArquivado(arquivado: Boolean): List<QuadroResumo> = synchronized(banco.trava) {
        conn.prepareStatement(
            """
            SELECT q.id, q.nome, q.cor, q.arquivado, q.created_at,
                   (SELECT COUNT(*) FROM cartoes c
                     JOIN colunas col ON col.id = c.coluna_id
                    WHERE col.quadro_id = q.id) AS total
              FROM quadros q
             WHERE q.arquivado = ?
             ORDER BY q.created_at ASC, q.id ASC
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, if (arquivado) 1 else 0)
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

    fun renomearQuadro(id: Long, nome: String?, cor: String?, arquivado: Boolean? = null): Boolean = tx {
        if (nome == null && cor == null && arquivado == null) return@tx buscarQuadroExiste(id)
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
        conn.prepareStatement("UPDATE quadros SET ${partes.joinToString(", ")} WHERE id = ?").use { stmt ->
            valores.forEachIndexed { i, v ->
                when (v) {
                    is String -> stmt.setString(i + 1, v)
                    is Int -> stmt.setInt(i + 1, v)
                    else -> stmt.setString(i + 1, v.toString())
                }
            }
            stmt.setLong(valores.size + 1, id)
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
        for (coluna in origem.colunas) {
            val novaColunaId = inserirColuna(novoId, coluna.nome, coluna.posicao)
            for (cartao in coluna.cartoes) {
                inserirCartao(
                    novaColunaId, cartao.titulo, cartao.descricao,
                    cartao.prioridade, cartao.dataLimite, cartao.posicao
                )
            }
        }
        buscarQuadro(novoId)
    }

    fun excluirQuadro(id: Long): Boolean = tx {
        conn.prepareStatement("DELETE FROM quadros WHERE id = ?").use { stmt ->
            stmt.setLong(1, id)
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

    fun criarColuna(quadroId: Long, nome: String): ColunaResposta? {
        if (!buscarQuadroExiste(quadroId)) return null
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

    private fun listarColunasComCartoes(quadroId: Long): List<ColunaResposta> {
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
                        cartoes = listarCartoesDaColuna(id)
                    )
                }
                return lista
            }
        }
    }

    fun editarColuna(id: Long, nome: String?, posicao: Int?): Boolean {
        val coluna = buscarColuna(id) ?: return false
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

    fun excluirColuna(id: Long): Boolean = tx {
        val quadroId = quadroIdDaColuna(id) ?: return@tx false
        conn.prepareStatement("DELETE FROM colunas WHERE id = ?").use { stmt ->
            stmt.setLong(1, id)
            if (stmt.executeUpdate() == 0) return@tx false
        }
        renumerarColunas(idsColunasDoQuadro(quadroId))
        true
    }

    private fun quadroIdDaColuna(colunaId: Long): Long? {
        conn.prepareStatement("SELECT quadro_id FROM colunas WHERE id = ?").use { stmt ->
            stmt.setLong(1, colunaId)
            stmt.executeQuery().use { rs ->
                return if (rs.next()) rs.getLong(1) else null
            }
        }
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
        dataLimite: String?
    ): CartaoResposta? {
        if (quadroIdDaColuna(colunaId) == null) return null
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
            "SELECT id, titulo, descricao, prioridade, data_limite, posicao, created_at FROM cartoes WHERE id = ?"
        ).use { stmt ->
            stmt.setLong(1, id)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                CartaoResposta(
                    id = rs.getLong("id"),
                    titulo = rs.getString("titulo"),
                    descricao = rs.getString("descricao"),
                    prioridade = rs.getString("prioridade"),
                    dataLimite = rs.getString("data_limite"),
                    posicao = rs.getInt("posicao"),
                    createdAt = rs.getLong("created_at")
                )
            }
        }
    }

    private fun listarCartoesDaColuna(colunaId: Long): List<CartaoResposta> {
        conn.prepareStatement(
            "SELECT id, titulo, descricao, prioridade, data_limite, posicao, created_at FROM cartoes WHERE coluna_id = ? ORDER BY posicao ASC, id ASC"
        ).use { stmt ->
            stmt.setLong(1, colunaId)
            stmt.executeQuery().use { rs ->
                val lista = mutableListOf<CartaoResposta>()
                while (rs.next()) {
                    lista += CartaoResposta(
                        id = rs.getLong("id"),
                        titulo = rs.getString("titulo"),
                        descricao = rs.getString("descricao"),
                        prioridade = rs.getString("prioridade"),
                        dataLimite = rs.getString("data_limite"),
                        posicao = rs.getInt("posicao"),
                        createdAt = rs.getLong("created_at")
                    )
                }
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
        removerDataLimite: Boolean
    ): Boolean = tx {
        val atual = buscarCartao(id) ?: return@tx false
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
        conn.prepareStatement("UPDATE cartoes SET ${partes.joinToString(", ")} WHERE id = ?").use { stmt ->
            valores.forEachIndexed { i, v -> stmt.setString(i + 1, v as String) }
            stmt.setLong(valores.size + 1, id)
            stmt.executeUpdate() > 0
        }
    }

    fun excluirCartao(id: Long): Boolean = tx {
        val colunaId = colunaIdDoCartao(id) ?: return@tx false
        conn.prepareStatement("DELETE FROM cartoes WHERE id = ?").use { stmt ->
            stmt.setLong(1, id)
            if (stmt.executeUpdate() == 0) return@tx false
        }
        renumerarCartoes(colunaId, idsCartoesDaColuna(colunaId))
        true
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
    fun moverCartao(id: Long, colunaDestinoId: Long, posicao: Int): CartaoResposta? = tx {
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
}
