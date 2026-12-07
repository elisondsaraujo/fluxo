package com.fluxo

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.SerializationException
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap

/**
 * Autenticação do Fluxo — mesmo desenho do app irmão Vendi.
 *
 * - E-mail + senha com código de 6 dígitos (Resend), login só com
 *   e-mail verificado; sessões de 30 dias (só o hash do token no banco).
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
private const val JANELA_AUTH_MS = 15L * 60 * 1000
private const val REGISTRAR_GENERICO_MSG =
    "Se o e-mail estiver correto, você receberá um código de verificação."
private const val FALHA_ENVIO_CODIGO_MSG =
    "Não foi possível enviar o e-mail com o código. Confira a configuração do Resend e tente novamente."

/** Extrai o token de um header `Authorization` ("bearer" em qualquer caixa, com trim). */
fun tokenDeAuthorization(header: String?): String? {
    if (header == null || header.length < 7) return null
    if (!header.substring(0, 6).equals("Bearer", ignoreCase = true)) return null
    return header.substring(6).trim().takeIf { it.isNotEmpty() }
}

internal fun ApplicationCall.tokenBearer(): String? =
    tokenDeAuthorization(request.headers[HttpHeaders.Authorization])

/**
 * Guarda das rotas protegidas: valida o `Authorization: Bearer <token>`.
 * Responde 401 e retorna null quando não há sessão válida.
 */
internal suspend fun ApplicationCall.exigirAuth(repoAuth: RepositorioAuth): Long? {
    val token = tokenBearer()
    val sessao = token?.let { repoAuth.buscarSessao(it) }
    if (sessao == null) {
        respond(HttpStatusCode.Unauthorized, ErroResposta("Faça login para continuar."))
        return null
    }
    return sessao.usuarioId
}

/** IP do cliente: primeiro do X-Forwarded-For (proxy da Vercel) ou o IP da conexão. */
internal fun ApplicationCall.ipCliente(): String {
    val xff = request.headers["X-Forwarded-For"]
        ?.split(",")?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    return xff ?: request.local.remoteHost
}

/** URL base pública do app — usada no redirect do Google. */
fun baseUrl(): String =
    System.getenv("APP_BASE_URL")?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        ?: "http://localhost:8080"

private fun googleCredenciais(): Pair<String?, String?> =
    System.getenv("GOOGLE_CLIENT_ID")?.takeIf { it.isNotBlank() } to
        System.getenv("GOOGLE_CLIENT_SECRET")?.takeIf { it.isNotBlank() }

private fun Usuario.publico() = UsuarioPublico(id, email, nome, provider, emailVerificado)

/**
 * States anti-CSRF do OAuth em memória (10 min, teto de 1000): sem
 * o state batendo com o cookie, o callback rejeita — um atacante não
 * consegue fazer a vítima completar um fluxo iniciado por ele.
 */
object OAuthState {
    private data class Entrada(val criadoMs: Long)
    private val estados = ConcurrentHashMap<String, Entrada>()
    private const val VALIDADE_MS = 10L * 60 * 1000
    private const val MAX_ESTADOS = 1000

    fun gerar(): String {
        expurgar()
        if (estados.size >= MAX_ESTADOS) estados.clear()
        val state = Tokens.gerar()
        estados[state] = Entrada(System.currentTimeMillis())
        return state
    }

    fun consumir(state: String): Boolean {
        val entrada = estados.remove(state) ?: return false
        return System.currentTimeMillis() - entrada.criadoMs < VALIDADE_MS
    }

    private fun expurgar() {
        val agora = System.currentTimeMillis()
        estados.entries.removeIf { agora - it.value.criadoMs >= VALIDADE_MS }
    }

    /** Só para testes. */
    fun limpar() = estados.clear()
}

private fun ApplicationCall.emitirCookieStateOAuth(state: String) {
    response.cookies.append(
        Cookie(
            COOKIE_STATE_OAUTH, state,
            maxAge = 600, path = "/", httpOnly = true,
            extensions = mapOf("SameSite" to "Lax")
        )
    )
}

private fun ApplicationCall.limparCookieStateOAuth() {
    response.cookies.append(
        Cookie(
            COOKIE_STATE_OAUTH, "",
            maxAge = 0, path = "/", httpOnly = true,
            extensions = mapOf("SameSite" to "Lax")
        )
    )
}

private fun cookieStateConfere(cookie: String?, state: String?): Boolean =
    !cookie.isNullOrBlank() && !state.isNullOrBlank() && cookie == state

private suspend fun ApplicationCall.limitarAuth(email: String): Boolean {
    val ip = ipCliente()
    if (!RateLimit.tentar("auth:ip:$ip", 200, JANELA_AUTH_MS) ||
        !RateLimit.tentar("auth:ip-email:$ip:${email.lowercase()}", 10, JANELA_AUTH_MS)
    ) {
        respond(
            HttpStatusCode.TooManyRequests,
            ErroResposta("Muitas tentativas. Aguarde 15 minutos.")
        )
        return false
    }
    return true
}

private suspend fun ApplicationCall.limitarOAuthInicio(): Boolean {
    if (!RateLimit.tentar("auth:oauth-ip:${ipCliente()}", 200, JANELA_AUTH_MS)) {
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
 * Re-registro de um cadastro pendente: grava o hash da senha NOVA
 * (contra pré-sequestro: quem registrou primeiro não fica dono do
 * e-mail alheio) e reenvia o código, respeitando os 60 s — em silêncio,
 * porque a resposta do /registrar é genérica de propósito.
 */
private suspend fun registrarContaExistente(
    repoAuth: RepositorioAuth,
    email: String,
    senha: String,
    existente: Usuario
) {
    if (existente.provider != "email" || existente.emailVerificado) return
    repoAuth.atualizarSenhaERevogarSessoes(existente.id, hashSenhaEmIO(senha))
    val codigoSalvo = repoAuth.buscarCodigo(email)
    if (!repoAuth.podeReenviarCodigo(codigoSalvo)) return
    val resultado = gerarEEnviarCodigo(repoAuth, email)
    falhaEnvio(resultado)?.let { System.err.println("Falha no envio do código de cadastro: $it") }
}

fun Application.rotasAuth(repoAuth: RepositorioAuth) {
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
                if (!call.limitarAuth(email)) return@post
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
                    registrarContaExistente(repoAuth, email, req.senha, existente)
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
                    registrarContaExistente(repoAuth, email, req.senha, aposCorrida)
                    call.respond(
                        HttpStatusCode.Created,
                        MensagemResposta(ok = true, mensagem = REGISTRAR_GENERICO_MSG)
                    )
                    return@post
                }
                if (id == null) {
                    // Já existia (corrida sem exceção): mesmo ramo.
                    val apos = repoAuth.buscarUsuarioPorEmail(email)!!
                    registrarContaExistente(repoAuth, email, req.senha, apos)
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
                if (!call.limitarAuth(email)) return@post
                // Mensagem genérica de propósito: não revelar se o
                // e-mail existe, se o código expirou ou se acabou as tentativas.
                val generico = "Código inválido ou expirado."
                val usuario = repoAuth.buscarUsuarioPorEmail(email)
                if (usuario == null || !emIO { repoAuth.validarCodigo(email, req.codigo) }) {
                    return@post call.respond(HttpStatusCode.BadRequest, ErroResposta(generico))
                }
                repoAuth.marcarEmailVerificado(usuario.id)
                repoAuth.consumirCodigo(email)
                val token = repoAuth.criarSessao(usuario.id)
                repoAuth.adotarOrfaos(usuario.id)
                repoAuth.expurgarExpirados()
                val atualizado = repoAuth.buscarUsuarioPorId(usuario.id)!!
                call.respond(HttpStatusCode.OK, SessaoResposta(token, atualizado.publico()))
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
                if (!call.limitarAuth(email)) return@post
                val generico401 = "E-mail ou senha inválidos."
                if (!Senhas.aceitaNoLogin(req.senha)) {
                    hashFalsoEmIO(req.senha)
                    return@post call.respond(
                        HttpStatusCode.Unauthorized, ErroResposta(generico401)
                    )
                }
                val usuario = repoAuth.buscarUsuarioPorEmail(email)
                val hash = usuario?.senhaHash
                if (usuario == null || hash == null || !verificarSenhaEmIO(req.senha, hash)) {
                    hashFalsoEmIO(req.senha)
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
                val token = repoAuth.criarSessao(usuario.id)
                repoAuth.adotarOrfaos(usuario.id)
                repoAuth.expurgarExpirados()
                call.respond(HttpStatusCode.OK, SessaoResposta(token, usuario.publico()))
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
                if (!call.limitarAuth(email)) return@post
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
                if (!call.limitarAuth(email)) return@post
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
                if (!call.limitarAuth(email)) return@post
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
                    !emIO { repoAuth.validarCodigo(email, req.codigo) }
                ) {
                    return@post call.respond(HttpStatusCode.BadRequest, ErroResposta(generico))
                }
                repoAuth.consumirCodigo(email)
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
                val token = call.tokenBearer()
                if (token != null) repoAuth.revogarSessao(token)
                call.respond(HttpStatusCode.NoContent)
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
                if (!call.limitarOAuthInicio()) return@get
                val state = OAuthState.gerar()
                // Vincula o state ao navegador: sem o cookie batendo
                // com o state, o callback rejeita.
                call.emitirCookieStateOAuth(state)
                val redirectUri = "${baseUrl()}/api/auth/google/callback"
                call.respondRedirect(GoogleOAuth.urlAutorizacao(clientId, redirectUri, state))
            }

            get("/google/callback") {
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
                    !OAuthState.consumir(state)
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
                            // O token vai no fragmento (#...): não é
                            // enviado ao servidor em nenhuma requisição.
                            call.respondRedirect("$base/#token=$token")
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
                    System.err.println("Falha no callback do Google: ${e.message}")
                    call.respond(
                        HttpStatusCode.BadGateway,
                        ErroResposta("Não foi possível concluir o login com Google. Tente novamente.")
                    )
                }
            }
        }
    }
}
