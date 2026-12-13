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
    val createdAt: Long,
    /** Progresso do checklist — 0/0 quando não há subtarefas. */
    val subtarefasTotal: Int = 0,
    val subtarefasConcluidas: Int = 0,
    /** Estado do cartão (Fase 1, migração v8; referência Kan Do). */
    val sinalizado: Boolean = false,
    val concluido: Boolean = false,
    val arquivado: Boolean = false
)

/** Detalhe completo do cartão (modal): o cartão + subtarefas, comentários e anexos. */
@Serializable
data class CartaoDetalhe(
    val id: Long,
    val titulo: String,
    val descricao: String,
    val prioridade: String,
    val dataLimite: String? = null,
    val posicao: Int,
    val createdAt: Long,
    val subtarefas: List<SubtarefaResposta> = emptyList(),
    val comentarios: List<ComentarioResposta> = emptyList(),
    val anexos: List<AnexoResposta> = emptyList(),
    val sinalizado: Boolean = false,
    val concluido: Boolean = false,
    val arquivado: Boolean = false
)

@Serializable
data class SubtarefaResposta(
    val id: Long,
    val titulo: String,
    val concluida: Boolean,
    val posicao: Int,
    val createdAt: Long
)

@Serializable
data class ComentarioResposta(
    val id: Long,
    val texto: String,
    val createdAt: Long
)

/** Metadados do anexo — o conteúdo só sai pelo download. */
@Serializable
data class AnexoResposta(
    val id: Long,
    val nome: String,
    val tipoMime: String,
    val tamanho: Long,
    val createdAt: Long
)

/** Anexo com o conteúdo, só para o download. */
data class AnexoComConteudo(
    val id: Long,
    val nome: String,
    val tipoMime: String,
    val tamanho: Long,
    val conteudo: ByteArray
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

/** Estado do cartão (Fase 1, migração v8): só os campos presentes mudam. */
@Serializable
data class EstadoCartaoRequest(
    val sinalizado: Boolean? = null,
    val concluido: Boolean? = null,
    val arquivado: Boolean? = null
)

@Serializable
data class MoverCartaoRequest(val colunaId: Long, val posicao: Int)

@Serializable
data class CriarSubtarefaRequest(val titulo: String)

@Serializable
data class EditarSubtarefaRequest(
    val titulo: String? = null,
    val concluida: Boolean? = null,
    val posicao: Int? = null
)

@Serializable
data class CriarComentarioRequest(val texto: String)

// ---------------------------------------------------------------------------
// Autenticação (login com e-mail+senha e Google)
// ---------------------------------------------------------------------------

@Serializable
data class RegistrarRequest(
    val email: String,
    val senha: String,
    val nome: String? = null,
    // Consentimento explícito do cadastro (checkbox obrigatório na
    // tela de criar conta): sem aceite dos Termos e da Política de
    // Privacidade o servidor recusa antes de qualquer consulta à
    // conta, então a recusa não vaza existência de cadastro.
    val aceiteTermos: Boolean = false
)

@Serializable
data class VerificarRequest(val email: String, val codigo: String)

@Serializable
data class LoginRequest(val email: String, val senha: String)

@Serializable
data class ReenviarRequest(val email: String)

@Serializable
data class EsqueciSenhaRequest(val email: String)

@Serializable
data class RedefinirSenhaRequest(val email: String, val codigo: String, val novaSenha: String)

@Serializable
data class TrocarSenhaRequest(val senhaAtual: String, val novaSenha: String)

/**
 * Exclusão da conta (DELETE /api/auth/conta): a senha atual só é
 * exigida quando a conta tem senha (provider `email`); conta só-Google
 * (sem senha) exclui só com a confirmação no frontend.
 */
@Serializable
data class ExcluirContaRequest(val senhaAtual: String? = null)

@Serializable
data class AuthConfig(val google: Boolean, val email: Boolean)

@Serializable
data class UsuarioPublico(
    val id: Long,
    val email: String,
    val nome: String?,
    val provider: String,
    val emailVerificado: Boolean
)

/**
 * Resposta de login/verificação (lote 3): SÓ o usuário — o token da
 * sessão viaja no cookie HttpOnly `fluxo_sessao` e nunca aparece no
 * corpo, para o JS não poder lê-lo.
 */
@Serializable
data class SessaoResposta(val usuario: UsuarioPublico)

@Serializable
data class MensagemResposta(val ok: Boolean, val mensagem: String)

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
    const val MAX_TITULO_SUBTAREFA = 200
    const val MAX_COMENTARIO = 5000
    /** Tamanho máximo de um anexo: 5 MiB. */
    const val MAX_ANEXO_BYTES: Long = 5L * 1024 * 1024
    /** Teto do corpo multipart TOTAL do upload (arquivo + demais partes): 6 MiB. */
    const val MAX_MULTIPART_TOTAL_BYTES: Long = 6L * 1024 * 1024
    /** Teto do nome do arquivo: 255 caracteres. */
    const val MAX_NOME_ARQUIVO = 255
    const val MAX_ANEXOS_POR_CARTAO = 10
    /**
     * Cota TOTAL de anexos por usuário: 100 MiB. Os arquivos vivem no
     * banco (Neon gratuito tem 0,5–1 GB); sem cota por usuário, um
     * único usuário autenticado enchia o banco com uploads de 5 MiB
     * dentro do rate limit de escrita. 100 MiB é generoso para uso
     * individual (20 arquivos no teto) e deixa margem para vários
     * usuários no plano gratuito.
     */
    const val COTA_ANEXOS_USUARIO_BYTES: Long = 100L * 1024 * 1024
    /** Paginação das listagens (`?limit=` e `?offset=`): padrão e teto. */
    const val LIMITE_PADRAO_LISTA = 100
    const val LIMITE_MAX_LISTA = 200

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
