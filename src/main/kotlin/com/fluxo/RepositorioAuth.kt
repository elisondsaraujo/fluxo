package com.fluxo

import java.sql.PreparedStatement

/**
 * Regras de dados da autenticação, sobre um [Banco].
 *
 * - Senhas: só o hash PBKDF2 (ver [Senhas]); nunca em texto claro.
 * - Sessões: só o hash SHA-256 do token (ver [Tokens]); o token em si
 *   só existe no cliente e na resposta do login/verificação.
 * - Códigos: só o hash SHA-256 do código de 6 dígitos (ver [Codigos]).
 * - Um código por e-mail: salvar um código apaga os anteriores do
 *   mesmo e-mail — pedir a redefinição invalida um código de cadastro
 *   pendente e vice-versa (o mais recente vale e o anterior morre).
 */
data class Usuario(
    val id: Long,
    val email: String,
    val nome: String?,
    val senhaHash: String?,
    val provider: String,
    val providerId: String?,
    val emailVerificado: Boolean,
    val createdAt: Long
)

data class Sessao(
    val id: Long,
    val usuarioId: Long,
    val tokenHash: String,
    val createdAt: Long,
    val expiraEm: Long
)

data class CodigoVerificacao(
    val id: Long,
    val email: String,
    val codigoHash: String,
    val tentativas: Int,
    val createdAt: Long,
    val expiraEm: Long
)

class RepositorioAuth(private val banco: Banco) {
    private val conn get() = banco.conexao

    private fun agora(): Long = System.currentTimeMillis()

    /** E-mails são únicos em minúsculas: a normalização vive no repositório
     * (última linha de defesa), não só nas rotas — nenhum chamador consegue
     * guardar "Ana@Exemplo.com" e "ana@exemplo.com" como contas diferentes. */
    private fun normalizarEmail(email: String): String = email.trim().lowercase()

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

    companion object {
        /** Sessão válida por 30 dias. */
        const val DURACAO_SESSAO_MS: Long = 30L * 24 * 60 * 60 * 1000

        /** Código de verificação válido por 10 minutos. */
        const val DURACAO_CODIGO_MS: Long = 10L * 60 * 1000

        /** Máximo de tentativas de um código antes de morrer. */
        const val MAX_TENTATIVAS_CODIGO = 5

        /** State anti-CSRF do OAuth válido por 10 minutos. */
        const val DURACAO_OAUTH_STATE_MS: Long = 10L * 60 * 1000

        /** Intervalo mínimo entre dois códigos para o mesmo e-mail. */
        const val INTERVALO_REENVIO_MS: Long = 60_000
    }

    // ------------------------------------------------------------------
    // Usuários
    // ------------------------------------------------------------------

    private fun mapearUsuario(rs: java.sql.ResultSet): Usuario = Usuario(
        id = rs.getLong("id"),
        email = rs.getString("email"),
        nome = rs.getString("nome"),
        senhaHash = rs.getString("senha_hash"),
        provider = rs.getString("provider"),
        providerId = rs.getString("provider_id"),
        emailVerificado = rs.getInt("email_verificado") != 0,
        createdAt = rs.getLong("created_at")
    )

    fun buscarUsuarioPorEmail(email: String): Usuario? = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT id, email, nome, senha_hash, provider, provider_id, email_verificado, created_at " +
                "FROM usuarios WHERE email = ?"
        ).use { stmt ->
            stmt.setString(1, normalizarEmail(email))
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else mapearUsuario(rs)
            }
        }
    }

    fun buscarUsuarioPorId(id: Long): Usuario? = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT id, email, nome, senha_hash, provider, provider_id, email_verificado, created_at " +
                "FROM usuarios WHERE id = ?"
        ).use { stmt ->
            stmt.setLong(1, id)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else mapearUsuario(rs)
            }
        }
    }

    fun buscarPorProvider(provider: String, providerId: String): Usuario? = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT id, email, nome, senha_hash, provider, provider_id, email_verificado, created_at " +
                "FROM usuarios WHERE provider = ? AND provider_id = ?"
        ).use { stmt ->
            stmt.setString(1, provider)
            stmt.setString(2, providerId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else mapearUsuario(rs)
            }
        }
    }

    /**
     * Cria a conta de e-mail+senha (ainda não verificada). Null se o e-mail já existe.
     * O nome é opcional: vazio usa o prefixo do e-mail ("ana@..." vira "ana").
     */
    fun criarUsuarioEmail(email: String, senhaHash: String, nome: String? = null): Long? = tx {
        val normalizado = normalizarEmail(email)
        if (buscarUsuarioPorEmail(normalizado) != null) return@tx null
        val nomeFinal = nome?.trim()?.takeIf { it.isNotEmpty() } ?: normalizado.substringBefore("@")
        conn.prepareStatement(
            "INSERT INTO usuarios (email, nome, senha_hash, provider, provider_id, email_verificado, created_at) " +
                "VALUES (?, ?, ?, 'email', NULL, 0, ?)",
            PreparedStatement.RETURN_GENERATED_KEYS
        ).use { stmt ->
            stmt.setString(1, normalizado)
            stmt.setString(2, nomeFinal)
            stmt.setString(3, senhaHash)
            stmt.setLong(4, agora())
            stmt.executeUpdate()
            stmt.generatedKeys.use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }
    }

    /**
     * Login com Google — vinculação ESTRITA (mesma regra do Vendi):
     * - mesmo provider + mesmo `sub` → conta existente (login).
     * - e-mail com outro provider, ou mesmo provider com outro `sub`
     *   → conflito: nada é criado nem vinculado, nenhuma sessão.
     * - e-mail novo + `emailVerificado` → cria a conta (já verificada).
     * - e-mail novo + e-mail NÃO verificado pelo Google → nada é criado.
     *
     * Exceção: conta de e-mail NUNCA verificada + Google verificou o
     * e-mail → a linha é CONVERTIDA em conta Google (ver abaixo).
     */
    sealed interface ResultadoOAuth {
        data class Ok(val usuarioId: Long, val criado: Boolean) : ResultadoOAuth
        data class EmailDeOutroProvedor(val providerExistente: String) : ResultadoOAuth
        data object EmailNaoVerificado : ResultadoOAuth
    }

    fun criarOuBuscarUsuarioOAuth(
        provider: String,
        providerId: String,
        email: String,
        emailVerificado: Boolean,
        nome: String? = null
    ): ResultadoOAuth = tx {
        val normalizado = normalizarEmail(email)
        // Nome explícito (do formulário ou do userinfo); sem ele, a conta
        // nova usa o prefixo do e-mail — mas um login sem nome NUNCA
        // apaga o nome que a conta já tem.
        val nomeInformado = nome?.trim()?.takeIf { it.isNotEmpty() }
        val nomeFinal = nomeInformado ?: normalizado.substringBefore("@")
        val porProvider = buscarPorProvider(provider, providerId)
        if (porProvider != null) {
            // Mesmo provider + mesmo sub: é a conta — mesmo que o e-mail
            // tenha mudado no Google, o `sub` é a identidade estável.
            // O nome do Google pode ter mudado: atualiza o perfil junto.
            if (nomeInformado != null && nomeInformado != porProvider.nome) {
                atualizarNome(porProvider.id, nomeInformado)
            }
            return@tx ResultadoOAuth.Ok(porProvider.id, false)
        }
        val porEmail = buscarUsuarioPorEmail(normalizado)
        if (porEmail != null) {
            // Conta de e-mail NUNCA verificada + Google verificou o e-mail:
            // CONVERTE a linha em conta Google em vez de recusar. A conta
            // pendente nunca foi — nem poderia ser — verificada sem o
            // Resend (o código de verificação nunca é entregue), e o
            // Google provou que quem está entrando é dono do endereço
            // (email_verified=true): a conversão não entrega nada a quem
            // já não seja dono do e-mail. A regra estrita CONTINUA para
            // conta verificada: se o e-mail já foi verificado, o conflito
            // permanece (abaixo). E se o Google não verificou o e-mail,
            // nada é convertido nem criado.
            if (porEmail.provider == "email" && !porEmail.emailVerificado) {
                if (!emailVerificado) return@tx ResultadoOAuth.EmailNaoVerificado
                converterContaPendenteEmGoogle(porEmail.id, provider, providerId)
                if (nomeInformado != null && nomeInformado != porEmail.nome) {
                    atualizarNome(porEmail.id, nomeInformado)
                }
                return@tx ResultadoOAuth.Ok(porEmail.id, false)
            }
            // E-mail já cadastrado com outro provider (ou outro `sub`):
            // conflito — nada criado, nada vinculado.
            return@tx ResultadoOAuth.EmailDeOutroProvedor(porEmail.provider)
        }
        if (!emailVerificado) return@tx ResultadoOAuth.EmailNaoVerificado
        val id = conn.prepareStatement(
            "INSERT INTO usuarios (email, nome, senha_hash, provider, provider_id, email_verificado, created_at) " +
                "VALUES (?, ?, NULL, ?, ?, 1, ?)",
            PreparedStatement.RETURN_GENERATED_KEYS
        ).use { stmt ->
            stmt.setString(1, normalizado)
            stmt.setString(2, nomeFinal)
            stmt.setString(3, provider)
            stmt.setString(4, providerId)
            stmt.setLong(5, agora())
            stmt.executeUpdate()
            stmt.generatedKeys.use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }
        ResultadoOAuth.Ok(id, true)
    }

    /**
     * Converte uma conta de e-mail pendente (nunca verificada) em conta
     * OAuth: apaga a senha (a conta passa a entrar só pelo provedor) e
     * marca o e-mail como verificado — o provedor já provou a posse do
     * endereço. O id e os dados da conta (quadros, tarefas) são mantidos.
     */
    private fun converterContaPendenteEmGoogle(usuarioId: Long, provider: String, providerId: String) {
        conn.prepareStatement(
            "UPDATE usuarios SET provider = ?, provider_id = ?, email_verificado = 1, senha_hash = NULL WHERE id = ?"
        ).use { stmt ->
            stmt.setString(1, provider)
            stmt.setString(2, providerId)
            stmt.setLong(3, usuarioId)
            stmt.executeUpdate()
        }
    }

    /** Atualiza só o nome de exibição (o Google pode ter mudado o display name). */
    private fun atualizarNome(usuarioId: Long, nome: String) {
        conn.prepareStatement(
            "UPDATE usuarios SET nome = ? WHERE id = ?"
        ).use { stmt ->
            stmt.setString(1, nome)
            stmt.setLong(2, usuarioId)
            stmt.executeUpdate()
        }
    }

    fun marcarEmailVerificado(usuarioId: Long) {
        synchronized(banco.trava) {
            conn.prepareStatement(
                "UPDATE usuarios SET email_verificado = 1 WHERE id = ?"
            ).use { stmt ->
                stmt.setLong(1, usuarioId)
                stmt.executeUpdate()
            }
        }
    }

    /** Troca a senha e revoga TODAS as sessões da conta (token roubado morre junto). */
    fun atualizarSenhaERevogarSessoes(usuarioId: Long, senhaHash: String) = tx {
        conn.prepareStatement(
            "UPDATE usuarios SET senha_hash = ? WHERE id = ?"
        ).use { stmt ->
            stmt.setString(1, senhaHash)
            stmt.setLong(2, usuarioId)
            stmt.executeUpdate()
        }
        conn.prepareStatement("DELETE FROM sessoes WHERE usuario_id = ?").use { stmt ->
            stmt.setLong(1, usuarioId)
            stmt.executeUpdate()
        }
    }

    // ------------------------------------------------------------------
    // Sessões
    // ------------------------------------------------------------------

    /** Cria a sessão e devolve o token (só o hash fica no banco). */
    fun criarSessao(usuarioId: Long): String {
        val token = Tokens.gerar()
        val agora = agora()
        synchronized(banco.trava) {
            conn.prepareStatement(
                "INSERT INTO sessoes (usuario_id, token_hash, created_at, expira_em) VALUES (?, ?, ?, ?)"
            ).use { stmt ->
                stmt.setLong(1, usuarioId)
                stmt.setString(2, Tokens.hash(token))
                stmt.setLong(3, agora)
                stmt.setLong(4, agora + DURACAO_SESSAO_MS)
                stmt.executeUpdate()
            }
        }
        return token
    }

    fun buscarSessao(token: String): Sessao? = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT id, usuario_id, token_hash, created_at, expira_em FROM sessoes WHERE token_hash = ?"
        ).use { stmt ->
            stmt.setString(1, Tokens.hash(token))
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                val sessao = Sessao(
                    id = rs.getLong("id"),
                    usuarioId = rs.getLong("usuario_id"),
                    tokenHash = rs.getString("token_hash"),
                    createdAt = rs.getLong("created_at"),
                    expiraEm = rs.getLong("expira_em")
                )
                if (sessao.expiraEm <= agora()) null else sessao
            }
        }
    }

    fun revogarSessao(token: String) {
        synchronized(banco.trava) {
            conn.prepareStatement("DELETE FROM sessoes WHERE token_hash = ?").use { stmt ->
                stmt.setString(1, Tokens.hash(token))
                stmt.executeUpdate()
            }
        }
    }

    /** Apaga sessões e códigos expirados (chamado a cada login). Devolve quantos foram apagados. */
    fun expurgarExpirados(): Int = tx {
        val agora = agora()
        val sessoes = conn.prepareStatement("DELETE FROM sessoes WHERE expira_em <= ?").use { stmt ->
            stmt.setLong(1, agora)
            stmt.executeUpdate()
        }
        val codigos = conn.prepareStatement("DELETE FROM codigos_verificacao WHERE expira_em <= ?").use { stmt ->
            stmt.setLong(1, agora)
            stmt.executeUpdate()
        }
        val oauthStates = expurgarOAuthStatesExpirados()
        sessoes + codigos + oauthStates
    }

    // ------------------------------------------------------------------
    // States anti-CSRF do OAuth (login com Google)
    // ------------------------------------------------------------------

    /**
     * Salva o state (só o hash SHA-256, como nas sessões) e expurga os
     * expirados. O state precisa sobreviver à troca de instância: na
     * Vercel o /google pode rodar numa instância e o callback noutra —
     * em memória, o callback não conhecia o state e o login caía em
     * "sessão expirada". No banco, qualquer instância valida
     * qualquer state.
     */
    fun salvarOAuthState(stateHash: String) {
        synchronized(banco.trava) {
            expurgarOAuthStatesExpirados()
            conn.prepareStatement(
                "INSERT INTO oauth_states (state_hash, criado_em) VALUES (?, ?)"
            ).use { stmt ->
                stmt.setString(1, stateHash)
                stmt.setLong(2, agora())
                stmt.executeUpdate()
            }
        }
    }

    /**
     * Consome o state: apaga a linha e devolve true só se existia e
     * tinha menos de 10 min. O DELETE é atômico — o mesmo state não
     * vale duas vezes, nem em duas instâncias ao mesmo tempo.
     */
    fun consumirOAuthState(stateHash: String): Boolean = synchronized(banco.trava) {
        conn.prepareStatement(
            "DELETE FROM oauth_states WHERE state_hash = ? AND criado_em > ?"
        ).use { stmt ->
            stmt.setString(1, stateHash)
            stmt.setLong(2, agora() - DURACAO_OAUTH_STATE_MS)
            stmt.executeUpdate() > 0
        }
    }

    /** Apaga os states com mais de 10 min. Devolve quantos foram apagados. */
    fun expurgarOAuthStatesExpirados(): Int = synchronized(banco.trava) {
        conn.prepareStatement(
            "DELETE FROM oauth_states WHERE criado_em <= ?"
        ).use { stmt ->
            stmt.setLong(1, agora() - DURACAO_OAUTH_STATE_MS)
            stmt.executeUpdate()
        }
    }

    // ------------------------------------------------------------------
    // Códigos de verificação
    // ------------------------------------------------------------------

    /**
     * Salva o código (só o hash) e devolve o código em texto claro para
     * o envio — o chamador envia por e-mail e descarta. Salvar apaga os
     * códigos anteriores do e-mail: um código por e-mail.
     */
    fun salvarCodigo(email: String): String = tx {
        val codigo = Codigos.gerar()
        val agora = agora()
        val normalizado = normalizarEmail(email)
        conn.prepareStatement("DELETE FROM codigos_verificacao WHERE email = ?").use { stmt ->
            stmt.setString(1, normalizado)
            stmt.executeUpdate()
        }
        conn.prepareStatement(
            "INSERT INTO codigos_verificacao (email, codigo_hash, tentativas, created_at, expira_em) " +
                "VALUES (?, ?, 0, ?, ?)"
        ).use { stmt ->
            stmt.setString(1, normalizado)
            stmt.setString(2, Codigos.hash(codigo))
            stmt.setLong(3, agora)
            stmt.setLong(4, agora + DURACAO_CODIGO_MS)
            stmt.executeUpdate()
        }
        codigo
    }

    fun buscarCodigo(email: String): CodigoVerificacao? = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT id, email, codigo_hash, tentativas, created_at, expira_em " +
                "FROM codigos_verificacao WHERE email = ?"
        ).use { stmt ->
            stmt.setString(1, normalizarEmail(email))
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                CodigoVerificacao(
                    id = rs.getLong("id"),
                    email = rs.getString("email"),
                    codigoHash = rs.getString("codigo_hash"),
                    tentativas = rs.getInt("tentativas"),
                    createdAt = rs.getLong("created_at"),
                    expiraEm = rs.getLong("expira_em")
                )
            }
        }
    }

    /** Pode pedir outro código? Só 60 s depois do anterior. */
    fun podeReenviarCodigo(codigo: CodigoVerificacao?): Boolean {
        if (codigo == null) return true
        return agora() - codigo.createdAt >= INTERVALO_REENVIO_MS
    }

    /**
     * Incremento atômico das tentativas: o UPDATE só acontece enquanto
     * `tentativas < 5`, então tentativas concorrentes não passam do teto.
     * Devolve false quando não há código ou o teto estourou.
     */
    fun registrarTentativaCodigo(email: String): Boolean = tx {
        val atualizados = conn.prepareStatement(
            "UPDATE codigos_verificacao SET tentativas = tentativas + 1 " +
                "WHERE email = ? AND tentativas < ?"
        ).use { stmt ->
            stmt.setString(1, normalizarEmail(email))
            stmt.setInt(2, MAX_TENTATIVAS_CODIGO)
            stmt.executeUpdate()
        }
        atualizados > 0
    }

    /** Valida o código (hash em tempo constante, expiração e tentativas). */
    fun validarCodigo(email: String, codigo: String): Boolean {
        val normalizado = normalizarEmail(email)
        val salvo = buscarCodigo(normalizado) ?: return false
        if (salvo.expiraEm <= agora()) return false
        if (salvo.tentativas >= MAX_TENTATIVAS_CODIGO) return false
        val esperado = Codigos.hash(codigo.trim())
        val ok = java.security.MessageDigest.isEqual(
            salvo.codigoHash.toByteArray(Charsets.UTF_8),
            esperado.toByteArray(Charsets.UTF_8)
        )
        if (!ok) registrarTentativaCodigo(normalizado)
        return ok
    }

    fun consumirCodigo(email: String) {
        synchronized(banco.trava) {
            conn.prepareStatement("DELETE FROM codigos_verificacao WHERE email = ?").use { stmt ->
                stmt.setString(1, normalizarEmail(email))
                stmt.executeUpdate()
            }
        }
    }

    // ------------------------------------------------------------------
    // Adoção de órfãos
    // ------------------------------------------------------------------

    /**
     * Quadros criados antes do login (sem dono) passam para a primeira
     * conta que fizer login. Depois de adotados, `usuario_id` deixa de
     * ser NULL e nenhuma outra conta os pega. Devolve quantos foram adotados.
     */
    fun adotarOrfaos(usuarioId: Long): Int = tx {
        conn.prepareStatement(
            "UPDATE quadros SET usuario_id = ? WHERE usuario_id IS NULL"
        ).use { stmt ->
            stmt.setLong(1, usuarioId)
            stmt.executeUpdate()
        }
    }
}
