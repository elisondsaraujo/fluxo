package com.fluxo

import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.http.content.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

fun main() {
    // DATABASE_URL manda (Postgres, na Vercel); sem ela, SQLite local.
    val banco = Banco.criar()
    val repo = Repositorio(banco)
    val repoAuth = RepositorioAuth(banco)
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080

    // Fail-fast: o callback do Google precisa de uma base URL pública
    // para montar o redirect URI. Sem Google, APP_BASE_URL é opcional.
    val googleConfigurado = System.getenv("GOOGLE_CLIENT_ID")?.isNotBlank() == true &&
        System.getenv("GOOGLE_CLIENT_SECRET")?.isNotBlank() == true
    val baseUrl = System.getenv("APP_BASE_URL")?.trim()?.takeIf { it.isNotEmpty() }
    if (googleConfigurado && baseUrl == null) {
        System.err.println(
            "ERRO: GOOGLE_CLIENT_ID e GOOGLE_CLIENT_SECRET estão definidos, " +
                "mas APP_BASE_URL não. Defina APP_BASE_URL com a URL pública do app " +
                "(ex.: https://fluxo-elisonaraujos-projects.vercel.app) " +
                "ou remova as credenciais do Google."
        )
        kotlin.system.exitProcess(1)
    }
    if (!EnvioEmail.configurado()) {
        println("Aviso: RESEND_API_KEY não definida — o login por e-mail não envia código (veja o README).")
    }

    println("Fluxo — quadro Kanban")
    println("Banco: ${banco.descricao()} | porta: $port")

    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        configureApp(banco, repo, repoAuth)
    }.start(wait = true)
}

fun Application.configureApp(banco: Banco, repo: Repositorio, repoAuth: RepositorioAuth) {
    install(ContentNegotiation) {
        json(
            Json {
                ignoreUnknownKeys = true
                prettyPrint = false
                // Sem isso, o kotlinx-serialization 1.11 omite campos com
                // valor padrão (ex.: `cartoes: []`) e o frontend quebra
                // ao ler `coluna.cartoes.length`.
                encodeDefaults = true
            }
        )
    }
    install(StatusPages) {
        exception<SerializationException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, ErroResposta("corpo inválido"))
        }
        exception<Throwable> { call, causa ->
            System.err.println("ERRO: ${causa.message}")
            call.respond(HttpStatusCode.InternalServerError, ErroResposta("erro interno"))
        }
    }
    rotasFluxo(repo, banco, repoAuth)
    rotasAuth(repoAuth)
    routing {
        staticResources("/", "static")
    }
}
