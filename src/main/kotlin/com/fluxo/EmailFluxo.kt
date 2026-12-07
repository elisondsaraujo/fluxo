package com.fluxo

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Envio do código de verificação por e-mail — provedor Resend
 * (https://resend.com), via HTTPS com o executor HTTP único. Mesmo
 * desenho do app irmão Vendi. Configuração por variáveis de ambiente:
 * - RESEND_API_KEY (obrigatória para enviar de verdade)
 * - RESEND_FROM (opcional, ex.: "Fluxo <contato@seudominio.com>")
 *
 * Sem RESEND_API_KEY, o envio fica em MODO DEV: o código NÃO é
 * registrado no log em nenhuma hipótese — nem o e-mail do usuário.
 * Os testes locais carimbam o código direto no banco em vez de lê-lo
 * do log. O código NUNCA vai na resposta da API.
 *
 * Detalhe do Resend gratuito: sem domínio verificado, o remetente
 * padrão `Fluxo <onboarding@resend.dev>` só entrega para o e-mail da
 * própria conta Resend — qualquer outro destinatário recebe 403. Para
 * enviar a outros e-mails, é preciso verificar um domínio no Resend e
 * definir `RESEND_FROM` com um endereço dele (ver README).
 */
object EnvioEmail {
    sealed interface Resultado {
        data object Enviado : Resultado
        data object ModoDev : Resultado
        data class Falha(val motivo: String) : Resultado
    }

    fun configurado(): Boolean =
        !System.getenv("RESEND_API_KEY").isNullOrBlank()

    /** Aviso de inicialização quando o remetente é o padrão de testes. */
    fun usaRemetentePadrao(): Boolean =
        configurado() && System.getenv("RESEND_FROM").isNullOrBlank()

    fun avisoRemetentePadrao(): String =
        "AVISO: RESEND_FROM não definido — os códigos de verificação saem de " +
            "onboarding@resend.dev, que só entrega para o e-mail da própria conta Resend " +
            "(outros destinatários recebem 403). Para enviar a outros e-mails, verifique " +
            "um domínio no Resend e defina RESEND_FROM com um endereço dele."

    /** O código NUNCA aparece no log, e o e-mail do usuário também não. */
    fun avisoModoDev(): String =
        "AVISO: EMAIL NÃO CONFIGURADO — modo dev. " +
            "Código de verificação não registrado no log. " +
            "Defina RESEND_API_KEY para enviar códigos de verdade."

    /** Envia o código de 6 dígitos para [email]. */
    fun enviarCodigo(email: String, codigo: String): Resultado {
        return enviarPara(
            email,
            codigo,
            assunto = "Seu código de verificação — Fluxo",
            texto = "Seu código de verificação do Fluxo é: $codigo\n\n" +
                "Ele expira em 10 minutos. Se você não pediu este código, ignore este e-mail.",
            html = "<p>Seu código de verificação do <strong>Fluxo</strong> é:</p>" +
                "<p style=\"font-size: 28px; font-weight: bold; letter-spacing: 6px;\">$codigo</p>" +
                "<p>Ele expira em 10 minutos. Se você não pediu este código, ignore este e-mail.</p>"
        )
    }

    /**
     * Envia o código de REDEFINIÇÃO de senha. O código é o mesmo de
     * 6 dígitos da verificação (mesma tabela, mesmo ciclo de vida) — só
     * o texto muda, para o usuário não confundir com o código de
     * cadastro. A senha só muda quando o código é usado em
     * POST /api/auth/redefinir-senha; ignorar o e-mail deixa tudo como está.
     */
    fun enviarCodigoRedefinicao(email: String, codigo: String): Resultado {
        return enviarPara(
            email,
            codigo,
            assunto = "Redefinir sua senha — Fluxo",
            texto = "Você pediu para redefinir a senha do Fluxo. Seu código é: $codigo\n\n" +
                "Ele expira em 10 minutos. Se você não pediu isso, ignore este e-mail — sua senha não muda.",
            html = "<p>Você pediu para redefinir a senha do <strong>Fluxo</strong>. Seu código é:</p>" +
                "<p style=\"font-size: 28px; font-weight: bold; letter-spacing: 6px;\">$codigo</p>" +
                "<p>Ele expira em 10 minutos. Se você não pediu isso, ignore este e-mail — sua senha não muda.</p>"
        )
    }

    /**
     * Envia um e-mail via Resend com assunto/texto/html dados. O [codigo]
     * só é usado no corpo do e-mail — nunca no log (ver [avisoModoDev]).
     */
    private fun enviarPara(email: String, codigo: String, assunto: String, texto: String, html: String): Resultado {
        val apiKey = System.getenv("RESEND_API_KEY")?.takeIf { it.isNotBlank() }
        if (apiKey == null) {
            // MODO DEV: sem provedor configurado. O código não vai para
            // o log do servidor em nenhuma hipótese — só o aviso genérico.
            System.err.println(avisoModoDev())
            return Resultado.ModoDev
        }
        val remetente = System.getenv("RESEND_FROM")?.takeIf { it.isNotBlank() }
            ?: "Fluxo <onboarding@resend.dev>"
        val corpo = buildJsonObject {
            put("from", remetente)
            put("to", email)
            put("subject", assunto)
            put("text", texto)
            put("html", html)
        }.toString()
        return try {
            HttpJson.postJson("https://api.resend.com/emails", apiKey, corpo)
            Resultado.Enviado
        } catch (e: Exception) {
            // Sem detalhes no log: a mensagem pode carregar o corpo da
            // resposta do Resend (com o e-mail do destinatário).
            System.err.println("Falha ao enviar e-mail via Resend")
            Resultado.Falha("falha no envio")
        }
    }
}
