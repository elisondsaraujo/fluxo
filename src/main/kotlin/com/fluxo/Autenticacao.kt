package com.fluxo

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Hashtable
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.naming.directory.InitialDirContext

/**
 * Núcleo de autenticação do Fluxo — mesmo desenho do app irmão Vendi
 * (Ktor + SQLite/Postgres). Tudo aqui usa só o que o JDK já tem
 * (javax.crypto, java.security, java.net) — nenhuma dependência nova.
 * As funções são puras (sem acesso ao banco nem à rede, exceto a
 * checagem de MX) para poderem ser testadas sem subir o servidor.
 */

/**
 * Senhas com PBKDF2-HMAC-SHA256, 600.000 iterações (recomendação atual
 * do OWASP Password Storage Cheat Sheet). Custa ~250–400 ms por hash
 * nesta VM — aceitável num login — e o teto de 128 caracteres no
 * cadastro impede que o custo vire DoS de CPU.
 */
object Senhas {
    const val ITERACOES = 600_000
    private const val TAMANHO_SALT = 16
    private const val TAMANHO_HASH = 32

    /** Teto de senha no cadastro (checado ANTES da consulta MX, lenta). */
    const val MAX_CADASTRO = 128

    /** Teto no login: maior que o do cadastro para não trancar contas legadas. */
    const val MAX_LOGIN = 1024

    /**
     * Piso de iterações aceito na verificação: um hash gravado com
     * menos iterações que isso (ex.: importado de um sistema antigo ou
     * forjado numa linha adulterada) é recusado — o custo baixo
     * permitiria força bruta barata contra a senha.
     */
    const val MIN_ITERACOES_ACEITAS = 100_000

    /** Erro de tamanho da senha no cadastro, ou null quando ok. */
    fun erroTamanhoCadastro(senha: String): String? = when {
        senha.length < 8 -> "A senha deve ter no mínimo 8 caracteres."
        senha.length > MAX_CADASTRO -> "A senha deve ter no máximo 128 caracteres."
        else -> null
    }

    /** Senhas acima do teto de login são recusadas com o 401 genérico. */
    fun aceitaNoLogin(senha: String): Boolean = senha.length <= MAX_LOGIN

    /** Formato: `pbkdf2$<iteracoes>$<salt_base64>$<hash_base64>`. */
    fun hash(senha: String): String = hash(senha, ITERACOES)

    fun hash(senha: String, iteracoes: Int): String {
        val salt = ByteArray(TAMANHO_SALT).also { SecureRandom().nextBytes(it) }
        val hash = derivar(senha, salt, iteracoes)
        val enc = Base64.getEncoder()
        return "pbkdf2\$$iteracoes\$${enc.encodeToString(salt)}\$${enc.encodeToString(hash)}"
    }

    /** Quantas iterações tem o hash guardado, ou null quando inválido. */
    fun iteracoesDe(armazenado: String): Int? {
        val partes = armazenado.split("$")
        if (partes.size != 4 || partes[0] != "pbkdf2") return null
        return partes[1].toIntOrNull()
    }

    /**
     * Hash falso para equalizar o tempo do login: quando o usuário não
     * existe (ou não tem senha — conta OAuth), roda o PBKDF2 com o mesmo
     * custo do hash real antes do 401 genérico. Sem ele, o login de
     * e-mail inexistente respondia sem gastar CPU e a diferença de tempo
     * revelava quais e-mails têm conta. O resultado é descartado.
     */
    fun hashFalso(senha: String) {
        derivar(senha, ByteArray(TAMANHO_SALT) { 0x5A }, ITERACOES)
    }

    fun verificar(senha: String, armazenado: String): Boolean {
        return try {
            val partes = armazenado.split("$")
            if (partes.size != 4 || partes[0] != "pbkdf2") return false
            val iteracoes = partes[1].toInt()
            // Piso de iterações: hash fraco não valida, mesmo com a
            // senha certa (ver MIN_ITERACOES_ACEITAS).
            if (iteracoes < MIN_ITERACOES_ACEITAS) return false
            val dec = Base64.getDecoder()
            val salt = dec.decode(partes[2])
            val esperado = dec.decode(partes[3])
            val calculado = derivar(senha, salt, iteracoes)
            // Comparação em tempo constante para não vazar o hash por timing.
            MessageDigest.isEqual(esperado, calculado)
        } catch (e: Exception) {
            false
        }
    }

    private fun derivar(senha: String, salt: ByteArray, iteracoes: Int): ByteArray {
        val spec = PBEKeySpec(senha.toCharArray(), salt, iteracoes, TAMANHO_HASH * 8)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
}

/** Tokens opacos de sessão. No banco fica SÓ o hash SHA-256 do token. */
object Tokens {
    private const val TAMANHO_TOKEN = 32

    /** Token aleatório que vai para o cliente (Bearer). */
    fun gerar(): String {
        val bytes = ByteArray(TAMANHO_TOKEN).also { SecureRandom().nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** Hash SHA-256 em hexadecimal — é isso que fica na tabela `sessoes`. */
    fun hash(token: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

/**
 * Códigos de verificação de e-mail (6 dígitos). No banco fica SÓ o
 * hash — com salt por código (ver [hash]): sem salt, os 900 mil
 * valores possíveis permitem reverter qualquer código vivo offline
 * num vazamento do banco; com salt aleatório por código, cada código
 * exige o seu próprio dicionário.
 */
object Codigos {
    fun gerar(): String {
        // 6 dígitos, sem zero à esquerda (100000–999999).
        val n = 100_000 + SecureRandom().nextInt(900_000)
        return n.toString()
    }

    /** Salt aleatório por código (16 bytes, hexadecimal). */
    fun gerarSalt(): String {
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * Hash do código: `SHA-256(salt + codigo)` quando há salt.
     * `salt == null` é o formato LEGADO (linhas gravadas antes da v6,
     * que ficam sem salt até expirarem — no máximo 10 min): só existe
     * para não invalidar códigos já emitidos na migração.
     */
    fun hash(codigo: String, salt: String?): String {
        val entrada = if (salt == null) codigo else salt + codigo
        val digest = MessageDigest.getInstance("SHA-256").digest(entrada.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Formato legado, sem salt — só para compatibilidade de testes. */
    fun hash(codigo: String): String = hash(codigo, null)
}

/** Validação de e-mail: sintaxe + existência do domínio (MX). */
object EmailUtil {
    private val emailRegex = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
    private const val TAMANHO_MAX_EMAIL = 160

    enum class DominioStatus { OK, SEM_MX, ERRO_DNS }

    /** Sintaxe e tamanho. Não toca na rede. */
    fun sintaxeValida(email: String): Boolean =
        email.length <= TAMANHO_MAX_EMAIL && emailRegex.matches(email.trim())

    /**
     * Checa o registro MX do domínio via DNS.
     * - OK: o domínio tem ao menos um MX.
     * - SEM_MX: o DNS respondeu, mas não há MX (domínio não recebe e-mail).
     * - ERRO_DNS: o DNS não respondeu / não foi possível consultar. NÃO é
     *   prova de que o domínio não existe, por isso o cadastro trata
     *   ERRO_DNS como "não foi possível verificar" e permite prosseguir
     *   (com aviso no log) em vez de bloquear o usuário.
     */
    fun verificarDominio(email: String): DominioStatus {
        val dominio = email.substringAfter("@", "")
        if (dominio.isBlank()) return DominioStatus.SEM_MX
        return try {
            val env = Hashtable<String, String>().apply {
                put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory")
                // Sem timeout explícito, um DNS que não responde deixaria
                // a thread presa até o timeout padrão da JVM.
                put("com.sun.jndi.dns.timeout.initial", "2000")
                put("com.sun.jndi.dns.timeout.retries", "2")
            }
            val ctx = InitialDirContext(env)
            try {
                val attrs = ctx.getAttributes("dns:$dominio", arrayOf("MX"))
                val mx = attrs.get("MX")
                if (mx != null && mx.size() > 0) DominioStatus.OK else DominioStatus.SEM_MX
            } finally {
                runCatching { ctx.close() }
            }
        } catch (e: Exception) {
            DominioStatus.ERRO_DNS
        }
    }
}

/** Rate limiting simples em memória (sem libs). */
object RateLimit {
    private data class Janela(var contador: Int, var inicioMs: Long, val janelaMs: Long)
    private val janelas = ConcurrentHashMap<String, Janela>()

    /** Última varredura de expurgo (amortizada: no máximo 1 por minuto). */
    private val ultimaVarreduraMs = java.util.concurrent.atomic.AtomicLong(0)

    /** Quantas varreduras de expurgo já rodaram — usado pelos testes. */
    @Volatile
    var totalVarreduras: Long = 0
        private set

    /**
     * Retorna true se a tentativa é permitida (e a registra) ou false se a
     * chave já estourou [maxTentativas] dentro de [janelaMs]. O mapa zera
     * no restart — aceito, porque o rate limit é proteção, não dado.
     */
    fun tentar(chave: String, maxTentativas: Int, janelaMs: Long): Boolean {
        val agora = System.currentTimeMillis()
        val ultimo = ultimaVarreduraMs.get()
        if (agora - ultimo >= 60_000 && ultimaVarreduraMs.compareAndSet(ultimo, agora)) {
            expurgarExpirados(agora)
        }
        val janela = janelas.compute(chave) { _, atual ->
            if (atual == null || agora - atual.inicioMs >= janelaMs) Janela(1, agora, janelaMs)
            else atual.copy(contador = atual.contador + 1)
        }!!
        return janela.contador <= maxTentativas
    }

    /** Remove as janelas cuja validade já passou. */
    fun expurgarExpirados(agoraMs: Long = System.currentTimeMillis()) {
        totalVarreduras++
        janelas.entries.removeIf { agoraMs - it.value.inicioMs >= it.value.janelaMs }
    }

    /** Quantas chaves estão guardadas — usado pelos testes. */
    fun tamanho(): Int = janelas.size

    /** Só para testes. */
    fun limpar() {
        janelas.clear()
        totalVarreduras = 0
        ultimaVarreduraMs.set(0)
    }
}

/**
 * Trabalho bloqueante fora do event loop: o Ktor/Netty atende as
 * requisições em poucas threads de evento — um PBKDF2 (~250–400 ms),
 * uma consulta DNS de MX (até ~6 s) ou um envio de e-mail prendia uma
 * delas e atrasava TODAS as outras requisições, inclusive o /health.
 * Esses trabalhos rodam em [Dispatchers.IO], que tem um pool próprio.
 */
suspend fun <T> emIO(bloco: suspend () -> T): T =
    withContext(Dispatchers.IO) { bloco() }

/** Hash PBKDF2 no dispatcher IO. */
suspend fun hashSenhaEmIO(senha: String): String = emIO { Senhas.hash(senha) }

/** Verificação PBKDF2 no dispatcher IO. */
suspend fun verificarSenhaEmIO(senha: String, hash: String): Boolean =
    emIO { Senhas.verificar(senha, hash) }

/** Hash falso de equalização de tempo no dispatcher IO. */
suspend fun hashFalsoEmIO(senha: String) = emIO { Senhas.hashFalso(senha) }

/** Consulta DNS de MX no dispatcher IO. */
suspend fun verificarDominioEmIO(email: String): EmailUtil.DominioStatus =
    emIO { EmailUtil.verificarDominio(email) }
