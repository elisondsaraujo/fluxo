package com.fluxo

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/**
 * Proteção contra DDoS/abuso na camada da aplicação (2026-12-12).
 *
 * Divisão honesta de responsabilidades:
 * - DDoS volumétrico (milhões de requisições falsas) é absorvido na
 *   BORDA: a Vercel coloca a rede dela na frente do app com mitigação
 *   de DDoS. Isso não é código nosso e não é prometido como se fosse.
 * - O que o app faz é rejeitar abuso BARATO e CEDO, sem gastar
 *   banco/CPU, e sem bloquear usuário legítimo (inclusive vários
 *   usuários atrás do mesmo IP/NAT): esta guarda global por IP em
 *   memória, o limite de tamanho de corpo, os headers de cache e os
 *   timeouts do Netty (ver [configureApp] e [main]). Os rate limits
 *   finos por rota (auth, escrita, senha atual) continuam no banco
 *   ([LimitadorRate]), valendo entre instâncias.
 *
 * A guarda é EM MEMÓRIA de propósito: um upsert no Neon por
 * requisição transformaria o próprio rate limit no gargalo (o plano
 * gratuito não aguenta uma escrita por hit). Em memória, cada
 * requisição custa uma operação num mapa — e a rejeição acontece no
 * interceptor, antes de roteamento, banco, hash de senha ou leitura
 * de corpo. O preço é ser POR INSTÂNCIA: no serverless há várias
 * instâncias e cada uma tem seu contador, então o teto efetivo é
 * (limite × instâncias). Isso ainda corta o flood de origem única
 * que cai repetidamente na mesma instância e, principalmente,
 * protege os recursos caros atrás dela; os limites no banco seguem
 * como a camada exata para auth/escrita.
 *
 * Limiares generosos de propósito: carregar o app custa ~10
 * requisições (HTML, CSS, JS, manifest, ícones, config, quadros) e
 * uso intenso (arrastar cartões, editar, anexar) fica em dezenas por
 * minuto por usuário. 1.200/min por IP = 20/s sustentadas: uma casa,
 * um escritório ou uma sala de aula inteira atrás do mesmo NAT
 * abrindo o app ao mesmo tempo (~30 × 10 requisições) não encosta
 * nisso; uma ferramenta de flood de origem única passa muito disso.
 * O /health tem balde próprio de 300/min: monitoramento legítimo
 * bate ~1/min, e o ping no banco (SELECT 1 sob trava) não vira
 * vetor de contenção.
 */
class GuardaAntiFlood(
    private val limitePorJanela: Int = LIMITE_POR_MINUTO,
    private val janelaMs: Long = JANELA_MS,
    private val limiteSaudePorJanela: Int = LIMITE_SAUDE_POR_MINUTO,
    private val relogio: () -> Long = System::currentTimeMillis
) {
    /** Resultado de uma tentativa: passou ou 429 com Retry-After. */
    data class Decisao(val permitido: Boolean, val retryAfterSegundos: Long)

    private class Janela(val inicioMs: Long, var contador: Int)

    private val janelas = ConcurrentHashMap<String, Janela>()
    private val ultimaLimpezaMs = AtomicLong(0)

    /**
     * Conta uma requisição da chave (IP) na janela fixa atual.
     * Janela expirada recomeça do zero. Ao estourar, devolve quantos
     * segundos faltam para a janela virar (Retry-After, no mínimo 1).
     * O `compute` do ConcurrentHashMap é atômico por chave: threads
     * simultâneas do mesmo IP não perdem incrementos.
     */
    fun tentar(chave: String, limite: Int = limitePorJanela): Decisao {
        val agora = relogio()
        limparExpiradasSePreciso(agora)
        var decisao = Decisao(permitido = true, retryAfterSegundos = 0)
        janelas.compute(chave) { _, atual ->
            if (atual == null || agora - atual.inicioMs >= janelaMs) {
                decisao = Decisao(permitido = true, retryAfterSegundos = 0)
                Janela(agora, 1)
            } else {
                atual.contador++
                decisao = if (atual.contador <= limite) {
                    Decisao(permitido = true, retryAfterSegundos = 0)
                } else {
                    val faltamMs = atual.inicioMs + janelaMs - agora
                    Decisao(
                        permitido = false,
                        retryAfterSegundos = ceil(faltamMs / 1000.0).toLong().coerceAtLeast(1)
                    )
                }
                atual
            }
        }
        return decisao
    }

    /** Balde do /health: mesmo mecanismo, limiar próprio. */
    fun tentarSaude(chave: String): Decisao = tentar("health:$chave", limiteSaudePorJanela)

    /**
     * Expurgo amortizado das janelas expiradas: sem ele, cada IP que
     * já passou ficaria no mapa para sempre (crescimento de memória
     * sob flood com IPs variados). Só varre quando o mapa passa de
     * [LIMITE_MAPA_PARA_LIMPEZA] entradas e no máximo 1 vez por
     * janela — a varredura nunca vira custo por requisição.
     */
    private fun limparExpiradasSePreciso(agora: Long) {
        if (janelas.size <= LIMITE_MAPA_PARA_LIMPEZA) return
        val ultima = ultimaLimpezaMs.get()
        if (agora - ultima < janelaMs) return
        if (!ultimaLimpezaMs.compareAndSet(ultima, agora)) return
        janelas.entries.removeIf { agora - it.value.inicioMs >= janelaMs }
    }

    companion object {
        /** Requisições por minuto por IP (todas as rotas, exceto /health). */
        const val LIMITE_POR_MINUTO = 1_200

        /** Requisições por minuto por IP só no /health. */
        const val LIMITE_SAUDE_POR_MINUTO = 300

        /** Janela fixa da guarda: 1 minuto. */
        const val JANELA_MS = 60_000L

        /** Acima disso, o expurgo de janelas expiradas é acionado. */
        const val LIMITE_MAPA_PARA_LIMPEZA = 4_096
    }
}

/**
 * Teto do corpo JSON das rotas /api (64 KiB). O maior corpo legítimo
 * é descrição/comentário de 5.000 caracteres (mesmo em UTF-8 de 4
 * bytes por caractere, ~20 KiB) — 64 KiB é generoso e corta o envio
 * de corpos gigantes que seriam lidos inteiros para a memória antes
 * de qualquer validação de campo.
 */
const val MAX_CORPO_JSON_BYTES: Long = 64L * 1024

private val ROTA_ANEXO = Regex("^/api/cartoes/\\d+/anexos$")

/**
 * Limite de corpo (Content-Length) por caminho, ou null sem limite
 * aqui. O upload de anexo mantém o teto multipart de 6 MiB (com
 * folga para os cabeçalhos das partes) e continua limitado em
 * streaming na rota; o resto da API fica em [MAX_CORPO_JSON_BYTES].
 * Função pura, testável.
 *
 * Limitação conhecida: corpo com `Transfer-Encoding: chunked` não
 * traz Content-Length e não é cortado por esta checagem — o upload
 * multipart continua limitado em streaming, e a guarda anti-flood
 * limita a taxa. Navegadores e clientes comuns enviam
 * Content-Length.
 */
fun limiteCorpoPara(caminho: String): Long? = when {
    ROTA_ANEXO.matches(caminho) -> Validacao.MAX_MULTIPART_TOTAL_BYTES + MAX_CORPO_JSON_BYTES
    caminho.startsWith("/api") -> MAX_CORPO_JSON_BYTES
    else -> null
}

/**
 * Cache-Control por caminho (função pura, testável):
 * - API e /health: `no-store` — resposta com sessão/dado do usuário
 *   nunca fica em cache de navegador ou intermediário.
 * - HTML, fluxo.js e fluxo.css: `no-cache` — pode guardar, mas
 *   revalida sempre. Os nomes não têm hash de versão; cache longo
 *   aqui serviria JS velho depois de um deploy (o clássico "a
 *   mudança não chegou" no celular).
 * - sw.js: `no-cache, must-revalidate` — service worker velho
 *   travaria a atualização do PWA.
 * - manifest.json: 1 h; ícones do PWA: 1 dia — mudam raramente e
 *   são os arquivos que mais se repetem na instalação/abertura.
 * - resto (ex.: arquivo de verificação do Google): sem header,
 *   comportamento atual.
 */
fun cacheControlPara(caminho: String): String? = when {
    caminho.startsWith("/api") || caminho == "/health" -> "no-store"
    caminho == "/sw.js" -> "no-cache, must-revalidate"
    caminho in CAMINHOS_SEM_CACHE -> "no-cache"
    caminho == "/manifest.json" -> "public, max-age=3600"
    caminho.startsWith("/icon-") && caminho.endsWith(".png") -> "public, max-age=86400"
    else -> null
}

private val CAMINHOS_SEM_CACHE = setOf(
    "/", "/index.html", "/privacidade", "/termos",
    "/privacidade.html", "/termos.html", "/fluxo.js", "/fluxo.css"
)
