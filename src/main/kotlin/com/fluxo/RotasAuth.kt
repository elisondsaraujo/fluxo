package com.fluxo

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.SerializationException
import java.sql.SQLException

/**
 * Autenticação do Fluxo — mesmo desenho do app irmão Vendi.
 *
 * - E-mail + senha com código de 6 dígitos (Resend), login só com
 *   e-mail verificado; sessões de 7 dias (só o hash do token no banco)
 *   em cookie HttpOnly `fluxo_sessao` (lote 3) — o corpo da resposta
 *   NÃO traz o token e o header `Authorization: Bearer` não é mais
 *   aceito; bloqueio progressivo de login por e-mail (5/10/20 falhas
 *   → 5/15/60 min, DB-backed — ver [RepositorioAuth.LIMIARES_BLOQUEIO_LOGIN]).
 *   Escritas (`POST`/`PUT`/`PATCH`/`DELETE` em `/api/...`) exigem
 *   `Origin` própria quando o header está presente ([origemPermitida]).
 * - Google: authorization code flow com `state` anti-CSRF em cookie
 *   HttpOnly; sem credenciais, 501 e o botão desabilitado no frontend.
 * - Todas as respostas de erro de enumeração são genéricas de propósito:
 *   /registrar responde SEMPRE 201 (nada revela se a conta existe);
 *   /esqueci-senha SEMPRE 200 genérica (um 502 revelaria a existência
 *   da conta). Só /reenviar-codigo responde 429/502 — quem chama essa
 *   rota já provou (via registrar/login) que o cadastro pendente existe.
 * - O código NUNCA vai para o log nem para a resposta da API.
 */

private const val COOKIE_STATE_OAUTH = "fluxo_oauth_state"
/** Nome do cookie de sessão (lote 3): o token NUNCA vai para o JS. */
const val COOKIE_SESSAO = "fluxo_sessao"
/** Validade do cookie de sessão em segundos: 7 dias, igual a `DURACAO_SESSAO_MS`. */
const val MAX_AGE_COOKIE_SESSAO = 7 * 24 * 60 * 60
private const val JANELA_AUTH_MS = 15L * 60 * 1000
private const val REGISTRAR_GENERICO_MSG =
    "Se o e-mail estiver correto, você receberá um código de verificação."
private const val FALHA_ENVIO_CODIGO_MSG =
    "Não foi possível enviar o código agora. Tente novamente em alguns minutos."
/** Tentativas de senha atual (trocar-senha/excluir conta) por usuário. */
private const val MAX_TENTATIVAS_SENHA_ATUAL = 5
/** Tentativas de senha atual por IP (agregado, todas as contas). */
private const val MAX_TENTATIVAS_SENHA_ATUAL_IP = 20
private const val JANELA_SENHA_ATUAL_MS = 15L * 60 * 1000

/**
 * Cookie de sessão (lote 3): o token aleatório vai para o navegador
 * SÓ neste cookie HttpOnly — o JS não o lê (nada de localStorage) e o
 * corpo da resposta NÃO traz mais o token (ver [SessaoResposta]).
 * `Secure` só em HTTPS: vale a base configurada ([cookieStateSeguro])
 * OU a própria requisição ter chegado por HTTPS ([cookieSeguro]) —
 * sem `APP_BASE_URL` em produção, o cookie não sai mais sem `Secure`
 * atrás do proxy da Vercel. `SameSite=Lax` impede o envio
 * em POSTs vindos de outro site; a checagem de `Origin`
 * ([origemPermitida]) é a segunda camada para as escritas. Funções
 * puras para testar sem subir o servidor.
 */
fun cookieSessao(
    token: String,
    base: String,
    seguro: Boolean = cookieStateSeguro(base)
): Cookie = Cookie(
    COOKIE_SESSAO, token,
    maxAge = MAX_AGE_COOKIE_SESSAO, path = "/", httpOnly = true,
    secure = seguro,
    extensions = mapOf("SameSite" to "Lax")
)

/** Cookie de sessão expirado (logout / troca de senha): apaga o do navegador. */
fun cookieSessaoExpirado(
    base: String,
    seguro: Boolean = cookieStateSeguro(base)
): Cookie = Cookie(
    COOKIE_SESSAO, "",
    maxAge = 0, path = "/", httpOnly = true,
    secure = seguro,
    extensions = mapOf("SameSite" to "Lax")
)

private fun ApplicationCall.emitirCookieSessao(token: String) {
    response.cookies.append(cookieSessao(token, baseUrl(), cookieSeguroNaRequisicao()))
}

private fun ApplicationCall.limparCookieSessao() {
    response.cookies.append(cookieSessaoExpirado(baseUrl(), cookieSeguroNaRequisicao()))
}

/**
 * O cookie desta requisição deve levar `Secure`? Sim quando a base
 * configurada é HTTPS ou quando a requisição chegou por HTTPS —
 * direto (scheme) ou atrás do proxy da Vercel (`X-Forwarded-Proto`).
 * Forjar `X-Forwarded-Proto: https` numa requisição HTTP só faz o
 * navegador descartar o próprio cookie: não é um rebaixamento de
 * segurança. Função pura para testar sem subir o servidor.
 */
fun cookieSeguro(base: String, scheme: String?, xForwardedProto: String?): Boolean {
    if (cookieStateSeguro(base)) return true
    if (scheme.equals("https", ignoreCase = true)) return true
    val primeiroProto = xForwardedProto?.split(",")?.firstOrNull()?.trim()
    return primeiroProto.equals("https", ignoreCase = true)
}

private fun ApplicationCall.cookieSeguroNaRequisicao(): Boolean = cookieSeguro(
    baseUrl(),
    request.local.scheme,
    request.headers["X-Forwarded-Proto"]
)

/** Token da sessão lido do cookie (ou null quando não há cookie). */
internal fun ApplicationCall.tokenSessaoCookie(): String? =
    request.cookies[COOKIE_SESSAO]

/**
 * Guarda das rotas protegidas: valida o cookie `fluxo_sessao`.
 * Responde 401 e retorna null quando não há sessão válida. O header
 * `Authorization: Bearer` NÃO é mais aceito (lote 3): o único
 * consumidor da API é o frontend (mesma origem), que usa o cookie —
 * aceitar Bearer manteria o token legível por JS, que é o que a
 * migração elimina.
 */
internal suspend fun ApplicationCall.exigirAuth(repoAuth: RepositorioAuth): Long? {
    val token = tokenSessaoCookie()
    val sessao = token?.let { repoAuth.buscarSessao(it) }
    if (sessao == null) {
        respond(HttpStatusCode.Unauthorized, ErroResposta("Faça login para continuar."))
        return null
    }
    return sessao.usuarioId
}

/**
 * Checagem de origem contra CSRF nas escritas (lote 3): o navegador
 * envia `Origin` em POST/PUT/PATCH/DELETE — o `SameSite=Lax` do
 * cookie já barra o envio em POSTs cross-site, mas não cobre
 * navegações GET de nível superior nem navegadores antigos, por isso
 * a segunda camada aqui (o interceptor em [configureApp] a aplica).
 * Regras:
 * - sem `Origin` (curl, scripts, e2e): permite — é o que clientes
 *   sem navegador enviam;
 * - `Origin` igual à base do app (`APP_BASE_URL`): permite;
 * - `Origin` com o MESMO host (e porta) do `Host` da requisição:
 *   permite — o app é servido em dois domínios na Vercel (o da
 *   APP_BASE_URL e o *.vercel.app gerado), e a origem de quem abriu
 *   o app no segundo domínio é legítima;
 * - qualquer outra coisa (incluindo o literal `null`, de iframes
 *   sandboxed, e origem malformada): 403.
 * Função pura para testar sem subir o servidor.
 */
fun origemPermitida(origem: String?, base: String, hostCabecalho: String?): Boolean {
    if (origem.isNullOrBlank()) return true
    val normalizada = origem.trim().trimEnd('/')
    if (normalizada.equals(base.trim().trimEnd('/'), ignoreCase = true)) return true
    val uri = runCatching { java.net.URI(normalizada) }.getOrNull() ?: return false
    val hostOrigem = uri.host?.takeIf { it.isNotBlank() } ?: return false
    val portaOrigem = if (uri.port != -1) uri.port
        else if (uri.scheme.equals("https", ignoreCase = true)) 443 else 80
    val hostReq = hostCabecalho?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val (hostReqSemColchetes, portaReq) = hostEPorta(hostReq, portaOrigem)
    return hostOrigem.equals(hostReqSemColchetes, ignoreCase = true) && portaOrigem == portaReq
}

/** Separa host e porta de um header `Host` ("exemplo.com:8080", "[::1]:8080" ou sem porta). */
private fun hostEPorta(hostCabecalho: String, portaPadrao: Int): Pair<String, Int> {
    val h = hostCabecalho.trim()
    if (h.startsWith("[")) {
        val fim = h.indexOf(']')
        if (fim == -1) return h.trim('[', ']') to portaPadrao
        val resto = h.substring(fim + 1).removePrefix(":")
        return h.substring(1, fim) to (resto.toIntOrNull() ?: portaPadrao)
    }
    val partes = h.split(":")
    if (partes.size == 2) return partes[0] to (partes[1].toIntOrNull() ?: portaPadrao)
    return h to portaPadrao
}

/**
 * IP do cliente: o ÚLTIMO valor do X-Forwarded-For, ou o IP da
 * conexão quando não há o header. A Vercel ANEXA o IP real no fim da
 * cadeia — os valores do início são forjáveis pelo cliente (qualquer
 * um manda `X-Forwarded-For: 1.2.3.4` e furtaria o balde de rate limit
 * de outro IP). Só o último, anexado pelo proxy confiável, vale.
 */
internal fun ApplicationCall.ipCliente(): String =
    ipDeXff(request.headers["X-Forwarded-For"]) ?: request.local.remoteHost

/** Último IP da cadeia X-Forwarded-For (função pura, testável). */
fun ipDeXff(xff: String?): String? =
    xff?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.lastOrNull()

/** URL base pública do app — usada no redirect do Google. */
fun baseUrl(): String =
    System.getenv("APP_BASE_URL")?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        ?: "http://localhost:8080"

private fun googleCredenciais(): Pair<String?, String?> =
    System.getenv("GOOGLE_CLIENT_ID")?.takeIf { it.isNotBlank() } to
        System.getenv("GOOGLE_CLIENT_SECRET")?.takeIf { it.isNotBlank() }

private fun Usuario.publico() = UsuarioPublico(id, email, nome, provider, emailVerificado)

/**
 * States anti-CSRF do OAuth guardados no BANCO (10 min, só o hash
 * SHA-256 do state — mesmo padrão das sessões): na Vercel o app roda
 * em containers sem afinidade de instância — o /google registra o
 * state numa instância e o callback pode cair noutra. Em memória, o
 * callback não conhecia o state e o login caía em "sessão expirada".
 * No banco, qualquer instância valida qualquer state. O cookie
 * continua como segundo fator (e é conferido antes de consumir).
 */
class OAuthState(private val repoAuth: RepositorioAuth) {
    fun gerar(): String {
        val state = Tokens.gerar()
        repoAuth.salvarOAuthState(Tokens.hash(state))
        return state
    }

    fun consumir(state: String): Boolean =
        repoAuth.consumirOAuthState(Tokens.hash(state))
}

/**
 * A base configurada é HTTPS? Com `Secure`, o navegador nunca envia
 * o cookie por HTTP — mas no desenvolvimento local
 * (http://localhost:8080) o cookie com `Secure` seria descartado e o
 * login quebraria. A decisão final combina esta checagem com o
 * scheme da requisição (ver [cookieSeguro]). Função pura para o
 * teste não depender da variável de ambiente.
 */
fun cookieStateSeguro(base: String): Boolean = base.startsWith("https://")

private fun ApplicationCall.emitirCookieStateOAuth(state: String) {
    response.cookies.append(
        Cookie(
            COOKIE_STATE_OAUTH, state,
            maxAge = 600, path = "/", httpOnly = true,
            secure = cookieSeguroNaRequisicao(),
            extensions = mapOf("SameSite" to "Lax")
        )
    )
}

private fun ApplicationCall.limparCookieStateOAuth() {
    response.cookies.append(
        Cookie(
            COOKIE_STATE_OAUTH, "",
            maxAge = 0, path = "/", httpOnly = true,
            secure = cookieSeguroNaRequisicao(),
            extensions = mapOf("SameSite" to "Lax")
        )
    )
}

private fun cookieStateConfere(cookie: String?, state: String?): Boolean =
    !cookie.isNullOrBlank() && !state.isNullOrBlank() && cookie == state

private suspend fun ApplicationCall.limitarAuth(email: String, limitador: LimitadorRate): Boolean {
    val ip = ipCliente()
    if (!limitador.tentar("auth:ip:$ip", 200, JANELA_AUTH_MS) ||
        !limitador.tentar("auth:ip-email:$ip:${email.lowercase()}", 10, JANELA_AUTH_MS)
    ) {
        respond(
            HttpStatusCode.TooManyRequests,
            ErroResposta("Muitas tentativas. Aguarde 15 minutos.")
        )
        return false
    }
    return true
}

private suspend fun ApplicationCall.limitarOAuthInicio(limitador: LimitadorRate): Boolean {
    if (!limitador.tentar("auth:oauth-ip:${ipCliente()}", 200, JANELA_AUTH_MS)) {
        respond(
            HttpStatusCode.TooManyRequests,
            ErroResposta("Muitas tentativas. Aguarde 15 minutos.")
        )
        return false
    }
    return true
}

/**
 * Limite de tentativas de SENHA ATUAL em /trocar-senha e
 * DELETE /conta: 5 por usuário + 20 por IP em 15 min, no mesmo balde
 * para os dois endpoints. Sem ele, quem roubou uma sessão podia
 * tentar adivinhar a senha atual sem freio (cada tentativa custa um
 * PBKDF2, mas não havia teto). Conta toda tentativa que chega à
 * verificação, certa ou errada. Responde 429 quando estoura.
 */
private suspend fun ApplicationCall.limitarSenhaAtual(
    usuarioId: Long,
    limitador: LimitadorRate
): Boolean {
    val ip = ipCliente()
    if (!limitador.tentar(
            "senha-atual:usuario:$usuarioId",
            MAX_TENTATIVAS_SENHA_ATUAL, JANELA_SENHA_ATUAL_MS
        ) ||
        !limitador.tentar(
            "senha-atual:ip:$ip",
            MAX_TENTATIVAS_SENHA_ATUAL_IP, JANELA_SENHA_ATUAL_MS
        )
    ) {
        respond(
            HttpStatusCode.TooManyRequests,
            ErroResposta("Muitas tentativas. Aguarde 15 minutos.")
        )
        return false
    }
    return true
}

/** Devolve a mensagem de falha quando o envio falhou (ou null quando ok/modo dev). Só loga. */
private fun falhaEnvio(resultado: EnvioEmail.Resultado): String? = when (resultado) {
    is EnvioEmail.Resultado.Enviado, EnvioEmail.Resultado.ModoDev -> null
    is EnvioEmail.Resultado.Falha -> FALHA_ENVIO_CODIGO_MSG
}

private suspend fun gerarEEnviarCodigo(repoAuth: RepositorioAuth, email: String): EnvioEmail.Resultado {
    val codigo = emIO { repoAuth.salvarCodigo(email) }
    return emIO { EnvioEmail.enviarCodigo(email, codigo) }
}

private suspend fun gerarEEnviarCodigoRedefinicao(repoAuth: RepositorioAuth, email: String): EnvioEmail.Resultado {
    val codigo = emIO { repoAuth.salvarCodigo(email) }
    return emIO { EnvioEmail.enviarCodigoRedefinicao(email, codigo) }
}

/**
 * Re-registro de um cadastro pendente: NÃO sobrescreve a senha (a
 * versão anterior gravava a senha nova sem autenticação — qualquer um
 * podia travar o cadastro alheio trocando a senha dele, um DoS no
 * cadastro). Só reenvia o código, respeitando os 60 s — em silêncio,
 * porque a resposta do /registrar é genérica de propósito. Quem
 * quiser trocar a senha de uma conta pendente usa /redefinir-senha
 * com o código válido.
 */
private suspend fun registrarContaExistente(
    repoAuth: RepositorioAuth,
    email: String,
    existente: Usuario
) {
    if (existente.provider != "email" || existente.emailVerificado) return
    val codigoSalvo = repoAuth.buscarCodigo(email)
    if (!repoAuth.podeReenviarCodigo(codigoSalvo)) return
    val resultado = gerarEEnviarCodigo(repoAuth, email)
    falhaEnvio(resultado)?.let { System.err.println("Falha no envio do código de cadastro: $it") }
}

fun Application.rotasAuth(repoAuth: RepositorioAuth, limitador: LimitadorRate) {
    val estadosOAuth = OAuthState(repoAuth)
    routing {
        route("/api/auth") {
            get("/config") {
                val (clientId, clientSecret) = googleCredenciais()
                call.respond(
                    AuthConfig(
                        google = clientId != null && clientSecret != null,
                        email = EnvioEmail.configurado()
                    )
                )
            }

            post("/registrar") {
                val req = try {
                    call.receive<RegistrarRequest>()
                } catch (_: SerializationException) {
                    return@post call.respond(
                        HttpStatusCode.BadRequest, ErroResposta("corpo inválido")
                    )
                }
                val email = req.email.trim().lowercase()
                if (!call.limitarAuth(email, limitador)) return@post
                // Consentimento antes de qualquer consulta à conta:
                // a recusa é idêntica exista ou não cadastro com este
                // e-mail, então não quebra a anti-enumeração.
                if (!req.aceiteTermos) {
                    return@post call.respond(
                        HttpStatusCode.BadRequest,
                        ErroResposta("É preciso aceitar os Termos de Serviço e a Política de Privacidade para criar a conta.")
                    )
                }
                if (!EmailUtil.sintaxeValida(email)) {
                    return@post call.respond(
                        HttpStatusCode.BadRequest, ErroResposta("Informe um e-mail válido.")
                    )
                }
                // Tamanho da senha ANTES da consulta MX (que é lenta).
                val erroSenha = Senhas.erroTamanhoCadastro(req.senha)
                if (erroSenha != null) {
                    return@post call.respond(HttpStatusCode.BadRequest, ErroResposta(erroSenha))
                }
                // O nome é só de exibição: corta no limite, sem bloquear.
                val nome = req.nome?.trim()?.take(100)?.takeIf { it.isNotEmpty() }
                when (verificarDominioEmIO(email)) {
                    EmailUtil.DominioStatus.SEM_MX -> {
                        return@post call.respond(
                            HttpStatusCode.BadRequest,
                            ErroResposta("O domínio deste e-mail não recebe mensagens. Confira o endereço digitado.")
                        )
                    }
                    EmailUtil.DominioStatus.ERRO_DNS -> {
                        // DNS indisponível não é prova de que o domínio
                        // não existe: permite prosseguir (com aviso).
                        System.err.println(
                            "AVISO: não foi possível verificar o MX do e-mail (DNS indisponível); cadastro permitido."
                        )
                    }
                    EmailUtil.DominioStatus.OK -> Unit
                }
                val existente = repoAuth.buscarUsuarioPorEmail(email)
                if (existente != null) {
                    // A resposta é a genérica de 201: nada aqui revela
                    // se a conta existe, se está pendente ou qual o
                    // método de login.
                    registrarContaExistente(repoAuth, email, existente)
                    call.respond(
                        HttpStatusCode.Created,
                        MensagemResposta(ok = true, mensagem = REGISTRAR_GENERICO_MSG)
                    )
                    return@post
                }
                val id = try {
                    repoAuth.criarUsuarioEmail(email, hashSenhaEmIO(req.senha), nome)
                } catch (e: SQLException) {
                    // Corrida: outro cadastro com o mesmo e-mail passou
                    // na checagem acima e o INSERT bateu no UNIQUE.
                    val aposCorrida = repoAuth.buscarUsuarioPorEmail(email)
                    if (aposCorrida == null) throw e
                    registrarContaExistente(repoAuth, email, aposCorrida)
                    call.respond(
                        HttpStatusCode.Created,
                        MensagemResposta(ok = true, mensagem = REGISTRAR_GENERICO_MSG)
                    )
                    return@post
                }
                if (id == null) {
                    // Já existia (corrida sem exceção): mesmo ramo.
                    val apos = repoAuth.buscarUsuarioPorEmail(email)!!
                    registrarContaExistente(repoAuth, email, apos)
                    call.respond(
                        HttpStatusCode.Created,
                        MensagemResposta(ok = true, mensagem = REGISTRAR_GENERICO_MSG)
                    )
                    return@post
                }
                // Falha no envio NÃO vira 502 aqui: o 502 só acontece
                // quando o envio foi tentado, ou seja, quando a conta
                // não existe — revelaria a existência. A conta e o
                // código já salvos continuam válidos e uma nova
                // tentativa de cadastro reenvia o código.
                val resultado = gerarEEnviarCodigo(repoAuth, email)
                falhaEnvio(resultado)?.let {
                    System.err.println("Falha no envio do código de cadastro: $it")
                }
                call.respond(
                    HttpStatusCode.Created,
                    MensagemResposta(ok = true, mensagem = REGISTRAR_GENERICO_MSG)
                )
            }

            post("/verificar") {
                val req = try {
                    call.receive<VerificarRequest>()
                } catch (_: SerializationException) {
                    return@post call.respond(
                        HttpStatusCode.BadRequest, ErroResposta("corpo inválido")
                    )
                }
                val email = req.email.trim().lowercase()
                if (!call.limitarAuth(email, limitador)) return@post
                // Mensagem genérica de propósito: não revelar se o
                // e-mail existe, se o código expirou ou se acabou as tentativas.
                val generico = "Código inválido ou expirado."
                val usuario = repoAuth.buscarUsuarioPorEmail(email)
                // Consumo ATÔMICO (validar + apagar numa só operação):
                // duas requisições paralelas com o mesmo código não
                // passam as duas — a segunda encontra a linha apagada.
                if (usuario == null || !emIO { repoAuth.consumirCodigoAtomico(email, req.codigo) }) {
                    return@post call.respond(HttpStatusCode.BadRequest, ErroResposta(generico))
                }
                repoAuth.marcarEmailVerificado(usuario.id)
                val token = repoAuth.criarSessao(usuario.id)
                repoAuth.adotarOrfaos(usuario.id)
                repoAuth.expurgarExpirados()
                val atualizado = repoAuth.buscarUsuarioPorId(usuario.id)!!
                call.emitirCookieSessao(token)
                call.respond(HttpStatusCode.OK, SessaoResposta(atualizado.publico()))
            }

            post("/login") {
                val req = try {
                    call.receive<LoginRequest>()
                } catch (_: SerializationException) {
                    return@post call.respond(
                        HttpStatusCode.BadRequest, ErroResposta("corpo inválido")
                    )
                }
                val email = req.email.trim().lowercase()
                if (!call.limitarAuth(email, limitador)) return@post
                // Bloqueio progressivo de login (DB-backed): 5/10/20
                // falhas → 5/15/60 min. Resposta 429 genérica, sem
                // revelar se a conta existe nem quanto falta.
                // ATENÇÃO — DoS de conta: um atacante pode travar a
                // conta da vítima com 5 senhas erradas; o login com
                // Google continua funcionando como saída.
                if (repoAuth.bloqueioLoginAte(email) != null) {
                    return@post call.respond(
                        HttpStatusCode.TooManyRequests,
                        ErroResposta("Muitas tentativas. Aguarde alguns minutos e tente novamente.")
                    )
                }
                val generico401 = "E-mail ou senha inválidos."
                if (!Senhas.aceitaNoLogin(req.senha)) {
                    hashFalsoEmIO(req.senha)
                    repoAuth.registrarFalhaLogin(email)
                    return@post call.respond(
                        HttpStatusCode.Unauthorized, ErroResposta(generico401)
                    )
                }
                val usuario = repoAuth.buscarUsuarioPorEmail(email)
                val hash = usuario?.senhaHash
                if (usuario == null || hash == null || !verificarSenhaEmIO(req.senha, hash)) {
                    hashFalsoEmIO(req.senha)
                    repoAuth.registrarFalhaLogin(email)
                    return@post call.respond(
                        HttpStatusCode.Unauthorized, ErroResposta(generico401)
                    )
                }
                if (!usuario.emailVerificado) {
                    // NÃO reenvia código: o 403 orienta o botão
                    // "Reenviar código" na tela de verificação.
                    return@post call.respond(
                        HttpStatusCode.Forbidden,
                        ErroResposta("Confirme seu e-mail antes de entrar. Use o botão \"Reenviar código\" na tela de verificação.")
                    )
                }
                repoAuth.limparFalhasLogin(email)
                val token = repoAuth.criarSessao(usuario.id)
                repoAuth.adotarOrfaos(usuario.id)
                repoAuth.expurgarExpirados()
                call.emitirCookieSessao(token)
                call.respond(HttpStatusCode.OK, SessaoResposta(usuario.publico()))
            }

            post("/reenviar-codigo") {
                val req = try {
                    call.receive<ReenviarRequest>()
                } catch (_: SerializationException) {
                    return@post call.respond(
                        HttpStatusCode.BadRequest, ErroResposta("corpo inválido")
                    )
                }
                val email = req.email.trim().lowercase()
                if (!call.limitarAuth(email, limitador)) return@post
                // Resposta genérica de propósito: não revelar se o e-mail existe.
                val generico = "Se houver um cadastro pendente para este e-mail, um novo código foi enviado."
                val usuario = repoAuth.buscarUsuarioPorEmail(email)
                if (usuario == null || usuario.emailVerificado || usuario.provider != "email") {
                    return@post call.respond(
                        HttpStatusCode.OK, MensagemResposta(ok = true, mensagem = generico)
                    )
                }
                // Quem chama esta rota já está na tela de verificação —
                // que só é alcançada após um cadastro/login com conta
                // pendente — e o próprio registrar já revela a
                // pendência. Avisar a falha (429/502), portanto, não
                // revela nada novo; não avisar deixaria o usuário
                // esperando um código que nunca chega.
                val codigoSalvo = repoAuth.buscarCodigo(email)
                if (!repoAuth.podeReenviarCodigo(codigoSalvo)) {
                    return@post call.respond(
                        HttpStatusCode.TooManyRequests,
                        ErroResposta("Aguarde 60 segundos antes de pedir outro código.")
                    )
                }
                val resultado = gerarEEnviarCodigo(repoAuth, email)
                val falha = falhaEnvio(resultado)
                if (falha != null) {
                    return@post call.respond(HttpStatusCode.BadGateway, ErroResposta(falha))
                }
                call.respond(HttpStatusCode.OK, MensagemResposta(ok = true, mensagem = generico))
            }

            post("/esqueci-senha") {
                val req = try {
                    call.receive<EsqueciSenhaRequest>()
                } catch (_: SerializationException) {
                    return@post call.respond(
                        HttpStatusCode.BadRequest, ErroResposta("corpo inválido")
                    )
                }
                val email = req.email.trim().lowercase()
                if (!call.limitarAuth(email, limitador)) return@post
                val generico = MensagemResposta(
                    ok = true,
                    mensagem = "Se a conta existir, enviamos um código de redefinição de senha para este e-mail."
                )
                if (!EmailUtil.sintaxeValida(email)) {
                    return@post call.respond(HttpStatusCode.OK, generico)
                }
                val usuario = repoAuth.buscarUsuarioPorEmail(email)
                // Conta inexistente ou OAuth (sem senha para redefinir):
                // responde o genérico sem enviar nada.
                if (usuario == null || usuario.provider != "email") {
                    return@post call.respond(HttpStatusCode.OK, generico)
                }
                val codigoSalvo = repoAuth.buscarCodigo(email)
                if (!repoAuth.podeReenviarCodigo(codigoSalvo)) {
                    return@post call.respond(HttpStatusCode.OK, generico)
                }
                val resultado = gerarEEnviarCodigoRedefinicao(repoAuth, email)
                // Só loga a falha: o 502 só acontece quando o envio foi
                // tentado, ou seja, quando a conta existe — revelaria
                // a existência.
                falhaEnvio(resultado)?.let {
                    System.err.println("Falha no envio do código de redefinição: $it")
                }
                call.respond(HttpStatusCode.OK, generico)
            }

            post("/redefinir-senha") {
                val req = try {
                    call.receive<RedefinirSenhaRequest>()
                } catch (_: SerializationException) {
                    return@post call.respond(
                        HttpStatusCode.BadRequest, ErroResposta("corpo inválido")
                    )
                }
                val email = req.email.trim().lowercase()
                if (!call.limitarAuth(email, limitador)) return@post
                val generico = "Código inválido ou expirado."
                // Tamanho da senha antes de qualquer consulta: mesma
                // ordem do registrar (o erro é sobre a senha, não
                // revela nada sobre a conta).
                val erroSenha = Senhas.erroTamanhoCadastro(req.novaSenha)
                if (erroSenha != null) {
                    return@post call.respond(HttpStatusCode.BadRequest, ErroResposta(erroSenha))
                }
                val usuario = repoAuth.buscarUsuarioPorEmail(email)
                if (usuario == null || usuario.provider != "email" ||
                    !emIO { repoAuth.consumirCodigoAtomico(email, req.codigo) }
                ) {
                    return@post call.respond(HttpStatusCode.BadRequest, ErroResposta(generico))
                }
                repoAuth.atualizarSenhaERevogarSessoes(usuario.id, hashSenhaEmIO(req.novaSenha))
                // O código prova a posse do e-mail: se a conta ainda
                // estava pendente, a redefinição a verifica junto.
                repoAuth.marcarEmailVerificado(usuario.id)
                call.respond(
                    HttpStatusCode.OK,
                    MensagemResposta(ok = true, mensagem = "Senha redefinida. Entre com a senha nova.")
                )
            }

            post("/logout") {
                val token = call.tokenSessaoCookie()
                if (token != null) repoAuth.revogarSessao(token)
                call.limparCookieSessao()
                call.respond(HttpStatusCode.NoContent)
            }

            /**
             * Troca a senha da conta logada. Exige a senha atual (quem
             * roubou só o token não troca a senha) e revoga TODAS as
             * sessões — inclusive a atual, que morre junto: o frontend
             * volta para a tela de login após a troca. Contas Google
             * (sem senha) não têm o que trocar: 400.
             */
            post("/trocar-senha") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@post
                val req = try {
                    call.receive<TrocarSenhaRequest>()
                } catch (_: SerializationException) {
                    return@post call.respond(
                        HttpStatusCode.BadRequest, ErroResposta("corpo inválido")
                    )
                }
                val erroSenha = Senhas.erroTamanhoCadastro(req.novaSenha)
                if (erroSenha != null) {
                    return@post call.respond(HttpStatusCode.BadRequest, ErroResposta(erroSenha))
                }
                val usuario = repoAuth.buscarUsuarioPorId(usuarioId)
                    ?: return@post call.respond(
                        HttpStatusCode.Unauthorized, ErroResposta("Faça login para continuar.")
                    )
                val hash = usuario.senhaHash
                if (hash == null) {
                    return@post call.respond(
                        HttpStatusCode.BadRequest,
                        ErroResposta("Sua conta entra com o Google e não tem senha para trocar.")
                    )
                }
                if (!call.limitarSenhaAtual(usuarioId, limitador)) return@post
                if (!verificarSenhaEmIO(req.senhaAtual, hash)) {
                    // 400, não 401: o api() do frontend trata qualquer
                    // 401 como sessão expirada e deslogaria o usuário —
                    // aqui a sessão está válida, só a senha atual está
                    // errada.
                    return@post call.respond(
                        HttpStatusCode.BadRequest, ErroResposta("Senha atual incorreta.")
                    )
                }
                repoAuth.atualizarSenhaERevogarSessoes(usuarioId, hashSenhaEmIO(req.novaSenha))
                repoAuth.limparFalhasLogin(usuario.email)
                // A sessão atual morreu junto com as outras: o cookie
                // vai expirado na resposta para o navegador apagá-lo.
                call.limparCookieSessao()
                call.respond(
                    HttpStatusCode.OK,
                    MensagemResposta(ok = true, mensagem = "Senha alterada. Entre novamente com a senha nova.")
                )
            }

            /**
             * Exclui a conta logada e TODOS os dados dela (ver
             * [RepositorioAuth.excluirConta]). Exige a senha atual
             * quando a conta tem senha — quem roubou só o token não
             * apaga a conta; conta só-Google (sem senha) exclui só com
             * a confirmação do frontend. Senha errada é 400, não 401:
             * o api() do frontend trata qualquer 401 como sessão
             * expirada e deslogaria o usuário — aqui a sessão está
             * válida, só a senha está errada (mesma regra do
             * /trocar-senha). A sessão morre junto com a conta e o
             * cookie vai expirado na resposta.
             */
            delete("/conta") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@delete
                val req = try {
                    call.receive<ExcluirContaRequest>()
                } catch (_: SerializationException) {
                    return@delete call.respond(
                        HttpStatusCode.BadRequest, ErroResposta("corpo inválido")
                    )
                }
                val usuario = repoAuth.buscarUsuarioPorId(usuarioId)
                    ?: return@delete call.respond(
                        HttpStatusCode.Unauthorized, ErroResposta("Faça login para continuar.")
                    )
                val hash = usuario.senhaHash
                if (hash != null) {
                    if (!call.limitarSenhaAtual(usuarioId, limitador)) return@delete
                    if (req.senhaAtual.isNullOrBlank() ||
                        !verificarSenhaEmIO(req.senhaAtual, hash)
                    ) {
                        return@delete call.respond(
                            HttpStatusCode.BadRequest, ErroResposta("Senha atual incorreta.")
                        )
                    }
                }
                repoAuth.excluirConta(usuarioId)
                call.limparCookieSessao()
                call.respond(
                    HttpStatusCode.OK,
                    MensagemResposta(ok = true, mensagem = "Conta excluída.")
                )
            }

            /**
             * Revoga todas as sessões do usuário EXCETO a atual (a que
             * chamou a rota): "encerrar outras sessões" do painel de
             * configurações. Devolve quantas foram revogadas.
             */
            post("/revogar-todas") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@post
                val token = call.tokenSessaoCookie()
                    ?: return@post call.respond(
                        HttpStatusCode.Unauthorized, ErroResposta("Faça login para continuar.")
                    )
                val revogadas = repoAuth.revogarSessoesExceto(usuarioId, token)
                call.respond(
                    HttpStatusCode.OK,
                    MensagemResposta(
                        ok = true,
                        mensagem = if (revogadas == 0) "Nenhuma outra sessão ativa."
                        else "Outras sessões encerradas ($revogadas)."
                    )
                )
            }

            get("/eu") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@get
                val usuario = repoAuth.buscarUsuarioPorId(usuarioId)
                    ?: return@get call.respond(
                        HttpStatusCode.Unauthorized, ErroResposta("Faça login para continuar.")
                    )
                call.respond(usuario.publico())
            }

            get("/google") {
                val (clientId, clientSecret) = googleCredenciais()
                if (clientId == null || clientSecret == null) {
                    return@get call.respond(
                        HttpStatusCode.NotImplemented,
                        ErroResposta("Login com Google não configurado. Defina GOOGLE_CLIENT_ID e GOOGLE_CLIENT_SECRET (ver README).")
                    )
                }
                if (!call.limitarOAuthInicio(limitador)) return@get
                val state = estadosOAuth.gerar()
                // Vincula o state ao navegador: sem o cookie batendo
                // com o state, o callback rejeita.
                call.emitirCookieStateOAuth(state)
                val redirectUri = "${baseUrl()}/api/auth/google/callback"
                call.respondRedirect(GoogleOAuth.urlAutorizacao(clientId, redirectUri, state))
            }

            get("/google/callback") {
                // Rate limit do callback (200/IP/15min, mesmo do
                // /google): sem ele, o callback — que troca código com
                // o Google e cria sessão — não tinha limite nenhum.
                // DB-backed ([LimitadorRate], v7), como os demais.
                if (!call.limitarOAuthInicio(limitador)) return@get
                val code = call.request.queryParameters["code"]
                val state = call.request.queryParameters["state"]
                val erro = call.request.queryParameters["error"]
                val base = baseUrl()
                if (erro != null) {
                    call.respondRedirect("$base/#erro=google-cancelado")
                    return@get
                }
                if (code.isNullOrBlank() || state.isNullOrBlank() ||
                    !cookieStateConfere(call.request.cookies[COOKIE_STATE_OAUTH], state) ||
                    !estadosOAuth.consumir(state)
                ) {
                    // O cookie é conferido ANTES de consumir o state:
                    // um cookie errado não queima o state (dá para
                    // tentar de novo dentro dos 10 min).
                    call.limparCookieStateOAuth()
                    call.respondRedirect("$base/#erro=google-sessao-invalida")
                    return@get
                }
                call.limparCookieStateOAuth()
                val (clientId, clientSecret) = googleCredenciais()
                if (clientId == null || clientSecret == null) {
                    call.respondRedirect("$base/#erro=google-nao-configurado")
                    return@get
                }
                try {
                    val googleUser = emIO {
                        GoogleOAuth.trocarCodigo(
                            clientId, clientSecret, code, "$base/api/auth/google/callback"
                        )
                    }
                    when (val resultado = repoAuth.criarOuBuscarUsuarioOAuth(
                        "google", googleUser.sub, googleUser.email.lowercase(), googleUser.emailVerificado,
                        googleUser.nome
                    )) {
                        is RepositorioAuth.ResultadoOAuth.Ok -> {
                            val token = repoAuth.criarSessao(resultado.usuarioId)
                            repoAuth.adotarOrfaos(resultado.usuarioId)
                            // A sessão viaja no cookie HttpOnly (lote 3):
                            // nada de token no fragmento, que o JS leria.
                            call.emitirCookieSessao(token)
                            call.respondRedirect("$base/")
                        }
                        is RepositorioAuth.ResultadoOAuth.EmailDeOutroProvedor -> {
                            // Sem vinculação automática e sem sessão:
                            // o usuário precisa entrar pelo método original.
                            System.err.println(
                                "Login com Google recusado: e-mail já cadastrado com " +
                                    "${resultado.providerExistente}; nenhuma sessão emitida."
                            )
                            call.respondRedirect(
                                "$base/#erro=conta-outro-login&provedor=${resultado.providerExistente}"
                            )
                        }
                        is RepositorioAuth.ResultadoOAuth.EmailNaoVerificado -> {
                            System.err.println(
                                "Login com Google recusado: e-mail não verificado pelo Google; nenhuma conta criada e nenhuma sessão emitida."
                            )
                            call.respondRedirect("$base/#erro=google-email-nao-verificado")
                        }
                    }
                } catch (e: Exception) {
                    // Só a classe: a mensagem pode carregar o corpo da
                    // resposta do Google (com dados do usuário).
                    System.err.println("Falha no callback do Google: ${e::class.simpleName}")
                    call.respond(
                        HttpStatusCode.BadGateway,
                        ErroResposta("Não foi possível concluir o login com Google. Tente novamente.")
                    )
                }
            }
        }
    }
}
