// Service worker do PWA do Fluxo: só rede (fetch passthrough).
// Não cacheia nada — em especial nenhuma resposta da API — para o
// app nunca servir dados desatualizados. A presença do worker é o
// que permite ao Chrome/Samsung Internet oferecer "Instalar aplicativo".
self.addEventListener("install", () => self.skipWaiting());

self.addEventListener("activate", (event) => event.waitUntil(self.clients.claim()));

self.addEventListener("fetch", () => {
  // Passthrough intencional: a requisição segue para a rede.
});
