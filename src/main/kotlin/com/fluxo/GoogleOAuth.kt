package com.fluxo

import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Fluxo OAuth2 "Entrar com Google" — authorization code flow. Mesmo
 * desenho do app irmão Vendi. Os segredos vêm de variáveis de ambiente
 * (GOOGLE_CLIENT_ID / GOOGLE_CLIENT_SECRET); sem eles, os endpoints
 * respondem 501 e o frontend desabilita o botão.
 *
 * O access_token é usado para buscar o userinfo (openid, email, sub,
 * email_verified) — o id_token do Google não é validado aqui porque a
 * identidade vem do endpoint userinfo autenticado com o token.
 *
 * SEM `access_type=offline`: ele faria o Google devolver um refresh
 * token, e o app nunca pediu nem usou esse refresh (a troca do código
 * só lê o `access_token` para o userinfo; a sessão do Fluxo é própria,
 * de 30 dias). Pedir um refresh sem usar é pedir um poder a mais sem
 * necessidade — e um refresh vazado valeria até ser revogado.
 */
object GoogleOAuth {
    data class UsuarioGoogle(
        val sub: String,
        val email: String,
        val emailVerificado: Boolean,
        /** Display name do perfil Google (campo `name` do userinfo). */
        val nome: String? = null
    )

    /** URL de autorização do Google. */
    fun urlAutorizacao(clientId: String, redirectUri: String, state: String): String {
        val q = FormUrl.encode(
            mapOf(
                "client_id" to clientId,
                "redirect_uri" to redirectUri,
                "response_type" to "code",
                "scope" to "openid email profile",
                "state" to state
            )
        )
        return "https://accounts.google.com/o/oauth2/v2/auth?$q"
    }

    /**
     * Extrai a identidade do userinfo — função pura para poder ser
     * testada com um userinfo mockado, sem rede e sem credenciais.
     */
    fun usuarioDeUserinfo(info: kotlinx.serialization.json.JsonObject): UsuarioGoogle {
        val sub = info["sub"]?.jsonPrimitive?.content
            ?: throw RuntimeException("Google não devolveu o identificador do usuário.")
        val email = info["email"]?.jsonPrimitive?.content
            ?: throw RuntimeException("Google não devolveu o e-mail.")
        val verificado = info["email_verified"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false
        val nome = info["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        return UsuarioGoogle(sub, email, verificado, nome)
    }

    /** Troca o `code` por tokens e busca o userinfo. */
    fun trocarCodigo(
        clientId: String,
        clientSecret: String,
        code: String,
        redirectUri: String
    ): UsuarioGoogle {
        val tokens = HttpJson.postForm(
            "https://oauth2.googleapis.com/token",
            mapOf(
                "code" to code,
                "client_id" to clientId,
                "client_secret" to clientSecret,
                "redirect_uri" to redirectUri,
                "grant_type" to "authorization_code"
            )
        )
        val accessToken = tokens["access_token"]?.jsonPrimitive?.content
            ?: throw RuntimeException("Google não devolveu access_token.")
        val info = HttpJson.getComBearer("https://openidconnect.googleapis.com/v1/userinfo", accessToken)
        return usuarioDeUserinfo(info)
    }
}
