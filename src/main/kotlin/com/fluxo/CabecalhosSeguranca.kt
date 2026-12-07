package com.fluxo

/**
 * Headers de segurança, enviados em TODAS as respostas do Ktor —
 * incluindo o `index.html` estático, as páginas legais, as rotas da
 * API, os erros do StatusPages e os redirects do OAuth — pelo
 * interceptor instalado em [configureApp] (fase Call, antes do
 * roteamento). Mesmo desenho do app irmão Vendi.
 *
 * Content-Security-Policy — o frontend é um arquivo só com `<script>`
 * e `<style>` inline, então a CSP precisa permitir exatamente isso, e
 * nada além:
 * - `script-src 'self' 'unsafe-inline'`: os scripts inline do
 *   `index.html` (não há scripts externos). O `unsafe-inline` é o
 *   preço de manter o frontend num arquivo só; sem ele, o app quebra.
 * - `style-src 'self' 'unsafe-inline'`: o CSS inline do `index.html`.
 * - `img-src 'self' https://images.unsplash.com https://i.postimg.cc`:
 *   só imagens da própria origem e desses dois hosts — o fundo da
 *   tela de login e da inicial é a foto de bolhas hospedada no
 *   Postimages (`i.postimg.cc/SKbXkJj8/153552-1-bgi3.jpg`, cópia da
 *   foto `photo-1709595113743` do Unsplash; o link direto serve a
 *   foto em 534×800) e o mármore das páginas legais
 *   (`photo-1611464763511`) continua no Unsplash. Nenhum outro host
 *   externo de imagem é permitido.
 * - `connect-src 'self'`: o frontend só chama a própria API.
 * - `font-src 'self'`: só a fonte do sistema, nenhuma webfont.
 * - `object-src 'none'`, `base-uri 'self'`, `form-action 'self'`,
 *   `frame-ancestors 'none'`: o app não usa plugins, não injeta
 *   `<base>`, só envia formulários para si mesmo e nunca pode ser
 *   embutido num `<iframe>` (anti-clickjacking, junto com o
 *   `X-Frame-Options: DENY`).
 * - `default-src 'self'`: o resto (áudio, vídeo, workers...) só da
 *   própria origem — o app não usa nada disso hoje.
 *
 * HSTS NÃO está aqui de propósito: o edge da Vercel já injeta
 * `Strict-Transport-Security: max-age=63072000; includeSubDomains;
 * preload` em produção (verificado por curl em 2026-12-07) — enviar
 * de novo duplicaria o header. Sobre HTTP (desenvolvimento local) o
 * HSTS é ignorado pelo navegador de qualquer forma.
 *
 * Referrer-Policy `no-referrer`: o app não tem nenhum uso legítimo do
 * Referer — não há links externos nem analytics. O token de sessão
 * vive no hash da URL (`/#token=...`, que nunca é enviado no Referer),
 * mas zerar o Referer elimina qualquer vazamento de detalhe da URL sem
 * custo.
 *
 * Permissions-Policy: o app não usa câmera, microfone nem
 * geolocalização — tudo negado.
 */
fun cabecalhosSeguranca(): Map<String, String> = mapOf(
    "Content-Security-Policy" to diretivasCsp(),
    "X-Content-Type-Options" to "nosniff",
    "X-Frame-Options" to "DENY",
    "Referrer-Policy" to "no-referrer",
    "Permissions-Policy" to "camera=(), microphone=(), geolocation=()"
)

/** A CSP, como uma string só (os testes conferem diretiva por diretiva). */
fun diretivasCsp(): String = listOf(
    "default-src 'self'",
    "script-src 'self' 'unsafe-inline'",
    "style-src 'self' 'unsafe-inline'",
    "img-src 'self' https://images.unsplash.com https://i.postimg.cc",
    "connect-src 'self'",
    "font-src 'self'",
    "object-src 'none'",
    "base-uri 'self'",
    "form-action 'self'",
    "frame-ancestors 'none'"
).joinToString("; ")
