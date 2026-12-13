package com.fluxo

import java.sql.PreparedStatement

/**
 * Regras de dados da autenticação, sobre um [Banco].
 *
 * - Senhas: só o hash PBKDF2 (ver [Senhas]); nunca em texto claro.
 * - Sessões: só o hash SHA-256 do token (ver [Tokens]); o token em si
 *   só existe no cliente e na resposta do login/verificação.
 * - Códigos: só o hash SHA-256(salt + codigo) (ver [Codigos]); o
 *   salt aleatório por código fica na coluna `salt` (v6).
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
    val createdAt: Long,
    /** Instante do aceite dos Termos/Privacidade (ms); null em contas anteriores à v9. */
    val aceiteTermosEm: Long?,
    /** Versão aceita (data das páginas legais); null em contas anteriores à v9. */
    val aceiteTermosVersao: String?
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
    /** Salt do hash (v6); null = linha legada, hash sem salt. */
    val salt: String?,
    val tentativas: Int,
    val createdAt: Long,
    val expiraEm: Long
)

/** Linha de bloqueio progressivo de login (tabela `tentativas_login`). */
data class TentativaLogin(
    val emailHash: String,
    val falhas: Int,
    val bloqueadoAte: Long,
    val atualizadoEm: Long
)

class RepositorioAuth(private val banco: Banco) {
    private val conn get() = banco.conexao

    private fun agora(): Long = System.currentTimeMillis()

    /** E-mails são únicos em minúsculas: a normalização vive no repositório
     * (última linha de defesa), não só nas rotas — nenhum chamador consegue
     * guardar "Ana@Exemplo.com" e "ana@exemplo.com" como contas diferentes. */
    private fun normalizarEmail(email: String): String = email.trim().lowercase()

    private fun <T> tx(bloco: () -> T): T = banco.transacao(bloco)

    companion object {
        /**
         * Sessão válida por 7 dias (antes: 30). Paliativo ao token em
         * `localStorage`: um token roubado vale menos tempo. Migrar
         * para cookie HttpOnly está PENDENTE (exige reescrever o
         * frontend) — ver README.
         */
        const val DURACAO_SESSAO_MS: Long = 7L * 24 * 60 * 60 * 1000

        /** Código de verificação válido por 10 minutos. */
        const val DURACAO_CODIGO_MS: Long = 10L * 60 * 1000

        /** Máximo de tentativas de um código antes de morrer. */
        const val MAX_TENTATIVAS_CODIGO = 5

        /** State anti-CSRF do OAuth válido por 10 minutos. */
        const val DURACAO_OAUTH_STATE_MS: Long = 10L * 60 * 1000

        /** Intervalo mínimo entre dois códigos para o mesmo e-mail. */
        const val INTERVALO_REENVIO_MS: Long = 60_000

        /**
         * Bloqueio progressivo de login: (falhas acumuladas →
         * duração do bloqueio). 5 falhas → 5 min; 10 → 15 min;
         * 20 ou mais → 60 min. O bloqueio é por e-mail (hash) e vive
         * no banco, então vale entre instâncias.
         *
         * ATENÇÃO — DoS de conta: um atacante pode travar a conta da
         * vítima com 5 senhas erradas. O login com Google continua
         * funcionando como saída (não passa por este bloqueio) — e a
         * vítima sempre pode redefinir a senha com o código do e-mail.
         */
        val LIMIARES_BLOQUEIO_LOGIN: List<Pair<Int, Long>> = listOf(
            5 to 5L * 60 * 1000,
            10 to 15L * 60 * 1000,
            20 to 60L * 60 * 1000
        )

        /**
         * Decaimento do contador de falhas de login: falhas antigas
         * não contam para sempre. O contador recomeça do zero quando
         * o bloqueio anterior já expirou ou quando não há falha há
         * mais de 60 min (a maior duração de bloqueio) — ver
         * [RepositorioAuth.registrarFalhaLogin]. Sem isso, 20 falhas
         * acumuladas em qualquer período deixavam a conta travável
         * por 60 min com uma única falha nova (DoS de conta por
         * atacante lento: 1 tentativa/hora mantinha a vítima
         * trancada indefinidamente).
         */
        const val JANELA_DECAIMENTO_FALHAS_MS: Long = 60L * 60 * 1000

        /**
         * Versão dos Termos de Serviço/Política de Privacidade aceita
         * na criação da conta, gravada em `aceite_termos_versao`
         * (migração v9). É a data de "Última atualização" das páginas
         * legais (`privacidade.html`/`termos.html`): ao alterar os
         * textos de forma relevante, atualizar a data nas páginas e
         * esta constante juntas, para o registro dizer exatamente
         * qual versão cada conta aceitou.
         */
        const val VERSAO_TERMOS_ACEITE = "2026-12-12"
    }

    // ------------------------------------------------------------------
    // Usuários
    // ------------------------------------------------------------------

    private fun mapearUsuario(rs: java.sql.ResultSet): Usuario {
        val aceiteEm = rs.getLong("aceite_termos_em")
        val aceiteEmNulo = rs.wasNull()
        return Usuario(
            id = rs.getLong("id"),
            email = rs.getString("email"),
            nome = rs.getString("nome"),
            senhaHash = rs.getString("senha_hash"),
            provider = rs.getString("provider"),
            providerId = rs.getString("provider_id"),
            emailVerificado = rs.getInt("email_verificado") != 0,
            createdAt = rs.getLong("created_at"),
            aceiteTermosEm = if (aceiteEmNulo) null else aceiteEm,
            aceiteTermosVersao = rs.getString("aceite_termos_versao")
        )
    }

    fun buscarUsuarioPorEmail(email: String): Usuario? = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT id, email, nome, senha_hash, provider, provider_id, email_verificado, created_at, " +
                "aceite_termos_em, aceite_termos_versao " +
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
            "SELECT id, email, nome, senha_hash, provider, provider_id, email_verificado, created_at, " +
                "aceite_termos_em, aceite_termos_versao " +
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
            "SELECT id, email, nome, senha_hash, provider, provider_id, email_verificado, created_at, " +
                "aceite_termos_em, aceite_termos_versao " +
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
     *
     * Pré-condição do chamador: o aceite dos Termos/Privacidade já foi
     * validado (o `/registrar` recusa sem `aceiteTermos=true` antes de
     * consultar a conta). A criação grava o instante e a versão do
     * aceite (v9); conta já existente não é tocada — re-registro não
     * vira preenchimento retroativo do campo.
     */
    fun criarUsuarioEmail(email: String, senhaHash: String, nome: String? = null): Long? = tx {
        val normalizado = normalizarEmail(email)
        if (buscarUsuarioPorEmail(normalizado) != null) return@tx null
        val nomeFinal = nome?.trim()?.takeIf { it.isNotEmpty() } ?: normalizado.substringBefore("@")
        val instante = agora()
        conn.prepareStatement(
            "INSERT INTO usuarios (email, nome, senha_hash, provider, provider_id, email_verificado, created_at, " +
                "aceite_termos_em, aceite_termos_versao) " +
                "VALUES (?, ?, ?, 'email', NULL, 0, ?, ?, ?)",
            PreparedStatement.RETURN_GENERATED_KEYS
        ).use { stmt ->
            stmt.setString(1, normalizado)
            stmt.setString(2, nomeFinal)
            stmt.setString(3, senhaHash)
            stmt.setLong(4, instante)
            stmt.setLong(5, instante)
            stmt.setString(6, VERSAO_TERMOS_ACEITE)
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
     *
     * O aceite dos Termos/Privacidade (v9) é gravado só na CRIAÇÃO da
     * conta Google — a tela de entrada traz a nota de concordância.
     * Login de conta existente e conversão de conta pendente não
     * preenchem nem sobrescrevem o registro: conta anterior à v9
     * continua com NULL, sem data retroativa inventada.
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
        val instante = agora()
        val id = conn.prepareStatement(
            "INSERT INTO usuarios (email, nome, senha_hash, provider, provider_id, email_verificado, created_at, " +
                "aceite_termos_em, aceite_termos_versao) " +
                "VALUES (?, ?, NULL, ?, ?, 1, ?, ?, ?)",
            PreparedStatement.RETURN_GENERATED_KEYS
        ).use { stmt ->
            stmt.setString(1, normalizado)
            stmt.setString(2, nomeFinal)
            stmt.setString(3, provider)
            stmt.setString(4, providerId)
            stmt.setLong(5, instante)
            stmt.setLong(6, instante)
            stmt.setString(7, VERSAO_TERMOS_ACEITE)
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

    /** Apaga todas as sessões do usuário EXCETO a do [tokenAtual] (que continua válida). */
    fun revogarSessoesExceto(usuarioId: Long, tokenAtual: String): Int = synchronized(banco.trava) {
        conn.prepareStatement(
            "DELETE FROM sessoes WHERE usuario_id = ? AND token_hash <> ?"
        ).use { stmt ->
            stmt.setLong(1, usuarioId)
            stmt.setString(2, Tokens.hash(tokenAtual))
            stmt.executeUpdate()
        }
    }

    // ------------------------------------------------------------------
    // Bloqueio progressivo de login (tabela `tentativas_login`, v6)
    // ------------------------------------------------------------------

    /** Hash do e-mail normalizado — é o único identificador guardado (nunca o e-mail). */
    private fun hashEmailLogin(email: String): String = Tokens.hash(normalizarEmail(email))

    /**
     * Até quando a conta está bloqueada (ms), ou null quando não há
     * bloqueio ativo. Linhas com bloqueio expirado não são apagadas
     * aqui — o contador só decai na próxima falha registrada (ver
     * [registrarFalhaLogin]): expirar o bloqueio não apaga a linha,
     * mas a próxima falha recomeça do zero em vez de re-bloquear
     * pelo limiar já atingido.
     */
    fun bloqueioLoginAte(email: String): Long? = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT bloqueado_ate FROM tentativas_login WHERE email_hash = ?"
        ).use { stmt ->
            stmt.setString(1, hashEmailLogin(email))
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                val ate = rs.getLong("bloqueado_ate")
                if (ate > agora()) ate else null
            }
        }
    }

    /**
     * Registra uma falha de login e devolve o novo `bloqueado_ate`
     * (ms) quando o limiar foi atingido, ou null quando ainda não há
     * bloqueio. A duração segue [LIMIARES_BLOQUEIO_LOGIN]: a cada
     * falha, o maior limiar já atingido vale — inclusive acima de 20
     * falhas (cada erro renova os 60 min) — MAS só dentro da
     * janela de atividade: o contador decai e recomeça do zero
     * quando o bloqueio anterior já expirou ou quando não há falha
     * há mais de [JANELA_DECAIMENTO_FALHAS_MS]. Sem o decaimento,
     * falhas antigas contavam para sempre e uma única falha nova
     * travava a conta por 60 min (DoS de conta por atacante lento).
     */
    fun registrarFalhaLogin(email: String): Long? = tx {
        val hash = hashEmailLogin(email)
        val agora = agora()
        // Linha existente (se houver): falhas, fim do bloqueio e
        // última falha — tudo o que o decaimento precisa decidir.
        val linha = conn.prepareStatement(
            "SELECT falhas, bloqueado_ate, atualizado_em FROM tentativas_login WHERE email_hash = ?"
        ).use { stmt ->
            stmt.setString(1, hash)
            stmt.executeQuery().use { rs ->
                if (rs.next()) Triple(rs.getInt(1), rs.getLong(2), rs.getLong(3)) else null
            }
        }
        val falhasAntes = if (linha == null) {
            0
        } else {
            val (falhas, bloqueadoAte, atualizadoEm) = linha
            // Decaimento: o contador recomeça do zero quando o
            // bloqueio anterior já expirou (bloqueado_ate no passado)
            // ou quando a última falha é mais velha que a janela —
            // falhas em rajada (minutos) continuam escalando 5/10/20
            // normalmente; só o histórico antigo é descartado.
            val decaiu = (bloqueadoAte > 0 && bloqueadoAte <= agora) ||
                atualizadoEm <= agora - JANELA_DECAIMENTO_FALHAS_MS
            if (decaiu) 0 else falhas
        }
        val falhas = falhasAntes + 1
        val duracao = LIMIARES_BLOQUEIO_LOGIN
            .filter { falhas >= it.first }
            .maxByOrNull { it.first }?.second
        val bloqueadoAte = if (duracao == null) 0L else agora + duracao
        if (linha == null) {
            conn.prepareStatement(
                "INSERT INTO tentativas_login (email_hash, falhas, bloqueado_ate, atualizado_em) " +
                    "VALUES (?, ?, ?, ?)"
            ).use { stmt ->
                stmt.setString(1, hash)
                stmt.setInt(2, falhas)
                stmt.setLong(3, bloqueadoAte)
                stmt.setLong(4, agora)
                stmt.executeUpdate()
            }
        } else {
            conn.prepareStatement(
                "UPDATE tentativas_login SET falhas = ?, bloqueado_ate = ?, atualizado_em = ? " +
                    "WHERE email_hash = ?"
            ).use { stmt ->
                stmt.setInt(1, falhas)
                stmt.setLong(2, bloqueadoAte)
                stmt.setLong(3, agora)
                stmt.setString(4, hash)
                stmt.executeUpdate()
            }
        }
        if (bloqueadoAte > 0) bloqueadoAte else null
    }

    /** Login com sucesso: zera o contador e o bloqueio. */
    fun limparFalhasLogin(email: String) {
        synchronized(banco.trava) {
            conn.prepareStatement("DELETE FROM tentativas_login WHERE email_hash = ?").use { stmt ->
                stmt.setString(1, hashEmailLogin(email))
                stmt.executeUpdate()
            }
        }
    }

    /** Linha de bloqueio (para testes). */
    fun buscarTentativaLogin(email: String): TentativaLogin? = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT email_hash, falhas, bloqueado_ate, atualizado_em FROM tentativas_login WHERE email_hash = ?"
        ).use { stmt ->
            stmt.setString(1, hashEmailLogin(email))
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else TentativaLogin(
                    emailHash = rs.getString("email_hash"),
                    falhas = rs.getInt("falhas"),
                    bloqueadoAte = rs.getLong("bloqueado_ate"),
                    atualizadoEm = rs.getLong("atualizado_em")
                )
            }
        }
    }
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
     * Salva o código (só o hash, com salt aleatório por código) e
     * devolve o código em texto claro para o envio — o chamador envia
     * por e-mail e descarta. Salvar apaga os códigos anteriores do
     * e-mail: um código por e-mail.
     */
    fun salvarCodigo(email: String): String = tx {
        val codigo = Codigos.gerar()
        val salt = Codigos.gerarSalt()
        val agora = agora()
        val normalizado = normalizarEmail(email)
        conn.prepareStatement("DELETE FROM codigos_verificacao WHERE email = ?").use { stmt ->
            stmt.setString(1, normalizado)
            stmt.executeUpdate()
        }
        conn.prepareStatement(
            "INSERT INTO codigos_verificacao (email, codigo_hash, salt, tentativas, created_at, expira_em) " +
                "VALUES (?, ?, ?, 0, ?, ?)"
        ).use { stmt ->
            stmt.setString(1, normalizado)
            stmt.setString(2, Codigos.hash(codigo, salt))
            stmt.setString(3, salt)
            stmt.setLong(4, agora)
            stmt.setLong(5, agora + DURACAO_CODIGO_MS)
            stmt.executeUpdate()
        }
        codigo
    }

    fun buscarCodigo(email: String): CodigoVerificacao? = synchronized(banco.trava) {
        conn.prepareStatement(
            "SELECT id, email, codigo_hash, salt, tentativas, created_at, expira_em " +
                "FROM codigos_verificacao WHERE email = ?"
        ).use { stmt ->
            stmt.setString(1, normalizarEmail(email))
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                CodigoVerificacao(
                    id = rs.getLong("id"),
                    email = rs.getString("email"),
                    codigoHash = rs.getString("codigo_hash"),
                    salt = rs.getString("salt"),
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

    /** Valida o código (hash com salt em tempo constante, expiração e tentativas). */
    fun validarCodigo(email: String, codigo: String): Boolean {
        val normalizado = normalizarEmail(email)
        val salvo = buscarCodigo(normalizado) ?: return false
        if (salvo.expiraEm <= agora()) return false
        if (salvo.tentativas >= MAX_TENTATIVAS_CODIGO) return false
        val esperado = Codigos.hash(codigo.trim(), salvo.salt)
        val ok = java.security.MessageDigest.isEqual(
            salvo.codigoHash.toByteArray(Charsets.UTF_8),
            esperado.toByteArray(Charsets.UTF_8)
        )
        if (!ok) registrarTentativaCodigo(normalizado)
        return ok
    }

    /**
     * Valida E consome o código numa única operação atômica: o
     * DELETE só apaga a linha quando o hash bate, o código não
     * expirou e ainda há tentativas — e só é válido quando
     * exatamente 1 linha foi afetada. Duas requisições paralelas
     * com o mesmo código não passam as duas: a segunda encontra a
     * linha já apagada. É o que /verificar e /redefinir-senha usam;
     * [validarCodigo] + [consumirCodigo] em chamadas separadas têm
     * a corrida (o segundo uso passava antes do DELETE).
     */
    fun consumirCodigoAtomico(email: String, codigo: String): Boolean = tx {
        val normalizado = normalizarEmail(email)
        val salvo = buscarCodigo(normalizado) ?: return@tx false
        if (salvo.expiraEm <= agora()) return@tx false
        if (salvo.tentativas >= MAX_TENTATIVAS_CODIGO) return@tx false
        val esperado = Codigos.hash(codigo.trim(), salvo.salt)
        val ok = java.security.MessageDigest.isEqual(
            salvo.codigoHash.toByteArray(Charsets.UTF_8),
            esperado.toByteArray(Charsets.UTF_8)
        )
        if (!ok) {
            // Código errado: incrementa as tentativas (mesma regra
            // de registrarTentativaCodigo, inline para não aninhar
            // transações — o UPDATE só acontece enquanto tentativas < 5).
            conn.prepareStatement(
                "UPDATE codigos_verificacao SET tentativas = tentativas + 1 " +
                    "WHERE email = ? AND tentativas < ?"
            ).use { stmt ->
                stmt.setString(1, normalizado)
                stmt.setInt(2, MAX_TENTATIVAS_CODIGO)
                stmt.executeUpdate()
            }
            return@tx false
        }
        val apagados = conn.prepareStatement(
            "DELETE FROM codigos_verificacao " +
                "WHERE email = ? AND codigo_hash = ? AND expira_em > ? AND tentativas < ?"
        ).use { stmt ->
            stmt.setString(1, normalizado)
            stmt.setString(2, salvo.codigoHash)
            stmt.setLong(3, agora())
            stmt.setInt(4, MAX_TENTATIVAS_CODIGO)
            stmt.executeUpdate()
        }
        apagados == 1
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
     * Quadros criados antes do login (sem dono) passam para o usuário
     * SOMENTE quando ele é o único usuário do sistema — o cenário
     * legado original (app single-user que ganhou login). Com dois ou
     * mais usuários, um quadro órfão NÃO é entregue a quem logar
     * primeiro: seria vazamento de dados de um dono desconhecido para
     * uma conta qualquer. Órfãos com vários usuários ficam sem dono
     * (invisíveis) até uma decisão manual. Devolve quantos adotou.
     */
    fun adotarOrfaos(usuarioId: Long): Int = tx {
        conn.prepareStatement(
            "UPDATE quadros SET usuario_id = ? WHERE usuario_id IS NULL " +
                "AND (SELECT COUNT(*) FROM usuarios) = 1 " +
                "AND EXISTS (SELECT 1 FROM usuarios WHERE id = ?)"
        ).use { stmt ->
            stmt.setLong(1, usuarioId)
            stmt.setLong(2, usuarioId)
            stmt.executeUpdate()
        }
    }

    // ------------------------------------------------------------------
    // Exclusão da conta
    // ------------------------------------------------------------------

    /**
     * Apaga a conta e TODOS os dados dela, numa só transação: usuário,
     * sessões, códigos de verificação, tentativas de login, baldes de
     * rate limit ligados ao usuário/e-mail e quadros (colunas, cartões,
     * subtarefas, comentários e anexos somem em cascata pela FK).
     * Quadros órfãos (`usuario_id` NULL) NÃO são apagados — não são
     * da conta. Nada de outro usuário é tocado: cada DELETE filtra
     * pelo id/e-mail desta conta. False quando a conta não existe.
     */
    fun excluirConta(usuarioId: Long): Boolean = tx {
        val usuario = buscarUsuarioPorId(usuarioId) ?: return@tx false
        val email = normalizarEmail(usuario.email)
        conn.prepareStatement("DELETE FROM codigos_verificacao WHERE email = ?").use { stmt ->
            stmt.setString(1, email)
            stmt.executeUpdate()
        }
        conn.prepareStatement("DELETE FROM tentativas_login WHERE email_hash = ?").use { stmt ->
            stmt.setString(1, hashEmailLogin(email))
            stmt.executeUpdate()
        }
        // Baldes de rate limit da conta: por usuário ("escrita:usuario:<id>")
        // e por e-mail ("auth:ip-email:<ip>:<email>"). Os baldes por IP
        // ("auth:ip:<ip>", "escrita:ip:<ip>") NÃO são apagados — são
        // compartilhados com outros usuários atrás do mesmo IP.
        conn.prepareStatement("DELETE FROM limites_rate WHERE chave = ?").use { stmt ->
            stmt.setString(1, "escrita:usuario:$usuarioId")
            stmt.executeUpdate()
        }
        conn.prepareStatement("DELETE FROM limites_rate WHERE chave = ?").use { stmt ->
            stmt.setString(1, "senha-atual:usuario:$usuarioId")
            stmt.executeUpdate()
        }
        conn.prepareStatement(
            "DELETE FROM limites_rate WHERE chave LIKE ? ESCAPE '\\'"
        ).use { stmt ->
            stmt.setString(1, "auth:ip-email:%:" + email.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_"))
            stmt.executeUpdate()
        }
        // Quadros do usuário (sem FK para usuarios: apagar explícito);
        // colunas, cartões, subtarefas, comentários e anexos caem em
        // cascata (FK ON DELETE CASCADE, com foreign_keys = ON).
        conn.prepareStatement("DELETE FROM quadros WHERE usuario_id = ?").use { stmt ->
            stmt.setLong(1, usuarioId)
            stmt.executeUpdate()
        }
        conn.prepareStatement("DELETE FROM sessoes WHERE usuario_id = ?").use { stmt ->
            stmt.setLong(1, usuarioId)
            stmt.executeUpdate()
        }
        conn.prepareStatement("DELETE FROM usuarios WHERE id = ?").use { stmt ->
            stmt.setLong(1, usuarioId)
            stmt.executeUpdate() > 0
        }
    }
}
