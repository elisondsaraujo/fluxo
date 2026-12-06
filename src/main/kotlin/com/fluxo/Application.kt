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
    val caminhoBanco = Banco.resolverCaminhoBanco(System.getenv("DB_PATH"))
    val banco = Banco(caminhoBanco)
    val repo = Repositorio(banco)
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080

    println("Fluxo — quadro Kanban")
    println("Banco: $caminhoBanco | porta: $port")

    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        configureApp(banco, repo)
    }.start(wait = true)
}

fun Application.configureApp(banco: Banco, repo: Repositorio) {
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
    rotasFluxo(repo, banco)
    routing {
        staticResources("/", "static")
    }
}
