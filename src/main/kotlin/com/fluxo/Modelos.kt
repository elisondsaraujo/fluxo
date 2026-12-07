package com.fluxo

import kotlinx.serialization.Serializable

// ---------------------------------------------------------------------------
// Respostas da API (o que o frontend recebe)
// ---------------------------------------------------------------------------

@Serializable
data class CartaoResposta(
    val id: Long,
    val titulo: String,
    val descricao: String,
    val prioridade: String,
    val dataLimite: String? = null,
    val posicao: Int,
    val createdAt: Long
)

@Serializable
data class ColunaResposta(
    val id: Long,
    val nome: String,
    val posicao: Int,
    val cartoes: List<CartaoResposta> = emptyList()
)

@Serializable
data class QuadroCompleto(
    val id: Long,
    val nome: String,
    val cor: String,
    val arquivado: Boolean = false,
    val createdAt: Long,
    val colunas: List<ColunaResposta> = emptyList()
)

@Serializable
data class QuadroResumo(
    val id: Long,
    val nome: String,
    val cor: String,
    val arquivado: Boolean = false,
    val createdAt: Long,
    val totalCartoes: Int
)

@Serializable
data class ErroResposta(val erro: String)

// ---------------------------------------------------------------------------
// Corpos de requisição
// ---------------------------------------------------------------------------

@Serializable
data class CriarQuadroRequest(
    val nome: String,
    /** "branco" (padrão) ou "consultorio". */
    val modelo: String = "branco",
    val cor: String? = null
)

@Serializable
data class RenomearQuadroRequest(
    val nome: String? = null,
    val cor: String? = null,
    /** Arquivar (true) ou restaurar (false) o quadro. */
    val arquivado: Boolean? = null
)

@Serializable
data class CriarColunaRequest(val nome: String)

@Serializable
data class EditarColunaRequest(val nome: String? = null, val posicao: Int? = null)

@Serializable
data class CriarCartaoRequest(
    val titulo: String,
    val descricao: String = "",
    val prioridade: String = "media",
    val dataLimite: String? = null
)

@Serializable
data class EditarCartaoRequest(
    val titulo: String? = null,
    val descricao: String? = null,
    val prioridade: String? = null,
    val dataLimite: String? = null,
    /** Quando true, apaga a data limite mesmo que dataLimite venha null. */
    val removerDataLimite: Boolean = false
)

@Serializable
data class MoverCartaoRequest(val colunaId: Long, val posicao: Int)

// ---------------------------------------------------------------------------
// Modelos de quadro — só colunas, nunca cartões de demonstração.
// O app começa vazio, pronto para uso real.
// ---------------------------------------------------------------------------

object Modelos {
    val BRANCO = listOf("A fazer", "Em andamento", "Concluído")
    val CONSULTORIO = listOf("Agendado", "Triagem", "Em consulta", "Concluído", "Cancelado")

    fun colunasDo(modelo: String): List<String>? = when (modelo) {
        "branco" -> BRANCO
        "consultorio" -> CONSULTORIO
        else -> null
    }
}

// ---------------------------------------------------------------------------
// Validação de entradas (400 quando inválida)
// ---------------------------------------------------------------------------

object Validacao {
    const val MAX_NOME_QUADRO = 100
    const val MAX_NOME_COLUNA = 100
    const val MAX_TITULO_CARTAO = 200
    const val MAX_DESCRICAO = 5000

    val PRIORIDADES = setOf("baixa", "media", "alta")

    private val COR_HEX = Regex("^#[0-9a-fA-F]{6}$")
    private val DATA_ISO = Regex("^\\d{4}-\\d{2}-\\d{2}$")

    /** Nome/título: sem espaços nas pontas, não vazio, dentro do teto. */
    fun textoValido(valor: String?, max: Int): String? {
        val limpo = valor?.trim() ?: return null
        if (limpo.isEmpty() || limpo.length > max) return null
        return limpo
    }

    fun prioridadeValida(valor: String?): Boolean = valor in PRIORIDADES

    fun corValida(valor: String?): Boolean = valor != null && COR_HEX.matches(valor)

    /** Data limite: null (sem prazo) ou AAAA-MM-DD válida de verdade. */
    fun dataLimiteValida(valor: String?): Boolean {
        if (valor == null) return true
        if (!DATA_ISO.matches(valor)) return false
        return try {
            java.time.LocalDate.parse(valor)
            true
        } catch (_: java.time.DateTimeException) {
            false
        }
    }
}
