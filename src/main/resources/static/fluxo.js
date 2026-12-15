
"use strict";
const CORES_QUADRO = ["#1d6b96", "#4c8e2d", "#c87f07", "#c23d2c", "#8c4f8c", "#00aecc"];
const CORES_QUADRO_NOMES = ["azul", "verde", "laranja", "vermelho", "roxo", "ciano"];
const PRIORIDADE_LABEL = { alta: "Alta", media: "Média", baixa: "Baixa" };

const $ = (s) => document.querySelector(s);
const quadroEl = $("#quadro");
const listaEl = $("#lista-visao");
const vazioEl = $("#vazio");
const buscaVaziaEl = $("#busca-vazia");
const arquivadosEl = $("#arquivados");
const barraQuadroEl = $("#barra-quadro");
const seletorEl = $("#seletor-quadros");
const buscaEl = $("#busca");
const alternadorEl = $("#alternador-visao");

let quadros = [];
let quadro = null;          // quadro completo aberto
let cartaoAberto = null;    // cartão no modal
let modeloEscolhido = "branco";
let corEscolhida = CORES_QUADRO[0];
let visaoAtual = "quadros"; // "quadros" | "arquivados"
let modoVisao = localStorage.getItem("fluxo-visao") === "lista" ? "lista" : "kanban";
let buscaTermo = "";

/* [inicio-armadilha-foco-modal] */
/* Armadilha de foco dos modais (acessibilidade): enquanto um modal
   está aberto, Tab e Shift+Tab circulam só entre os elementos
   focáveis dele; ao fechar, o foco volta para o elemento que abriu
   o modal. Vale para todos os `.modal-fundo` do app (novo quadro,
   cartão, cartões arquivados, compartilhar e configurações) — cada
   abertura registra o abridor e cada fechamento restaura o foco.
   O bloco é delimitado para o teste DOM extrair e exercitar estas
   funções num DOM mínimo, sem subir o app inteiro. */
const pilhaFocoModais = []; // [{ fundo, retorno, id }] — topo = modal atual
let sequenciaAberturaModal = 0;
const SELETOR_FOCAVEIS_MODAL =
  'a[href], button:not([disabled]), input:not([disabled]):not([type="hidden"]), ' +
  'select:not([disabled]), textarea:not([disabled]), [contenteditable="true"], ' +
  '[tabindex]:not([tabindex="-1"])';

function elementoVisivelParaFoco(el, limite) {
  if (!el || el.disabled || typeof el.focus !== "function") return false;
  if (el.closest('[hidden], [aria-hidden="true"], fieldset[disabled], [inert]')) return false;
  let atual = el;
  while (atual && atual !== limite) {
    const estilo = window.getComputedStyle ? window.getComputedStyle(atual) : null;
    if (estilo && (estilo.display === "none" ||
        estilo.visibility === "hidden" || estilo.visibility === "collapse")) {
      return false;
    }
    atual = atual.parentElement;
  }
  return true;
}

function elementosFocaveisModal(fundo) {
  if (!fundo) return [];
  return Array.from(fundo.querySelectorAll(SELETOR_FOCAVEIS_MODAL))
    .filter((el) => elementoVisivelParaFoco(el, fundo))
    .map((el, indice) => ({ el, indice, tab: el.tabIndex || 0 }))
    .sort((a, b) => {
      // Ordem de tabulação do navegador: tabindex positivo primeiro
      // (crescente), depois os demais na ordem do documento.
      const aPositivo = a.tab > 0, bPositivo = b.tab > 0;
      if (aPositivo && bPositivo) return a.tab - b.tab || a.indice - b.indice;
      if (aPositivo !== bPositivo) return aPositivo ? -1 : 1;
      return a.indice - b.indice;
    })
    .map((item) => item.el);
}

function entradaModalAtual() {
  for (let i = pilhaFocoModais.length - 1; i >= 0; i--) {
    const entrada = pilhaFocoModais[i];
    if (entrada.fundo.isConnected && entrada.fundo.classList.contains("aberto")) {
      return entrada;
    }
  }
  // Rede de segurança: modal aberto sem registro (não deve acontecer
  // nos fluxos do app) ainda prende o Tab; só não há abridor para
  // devolver o foco.
  const abertos = document.querySelectorAll(".modal-fundo.aberto");
  if (abertos.length > 0) return { fundo: abertos[abertos.length - 1], retorno: null, id: 0 };
  return null;
}

function registrarAberturaModal(fundo, retorno) {
  if (!fundo) return null;
  const candidato = retorno && retorno.nodeType === 1 ? retorno : document.activeElement;
  const retornoValido = candidato && candidato !== document.body &&
    !fundo.contains(candidato) ? candidato : null;
  const indiceAnterior = pilhaFocoModais.findIndex((e) => e.fundo === fundo);
  const anterior = indiceAnterior >= 0 ? pilhaFocoModais[indiceAnterior] : null;
  if (indiceAnterior >= 0) pilhaFocoModais.splice(indiceAnterior, 1);
  const entrada = {
    fundo,
    retorno: retornoValido || (anterior ? anterior.retorno : null),
    id: ++sequenciaAberturaModal,
  };
  pilhaFocoModais.push(entrada);
  return entrada;
}

function removerRegistroModal(fundo, entradaEsperada) {
  const indice = pilhaFocoModais.findIndex((e) =>
    e.fundo === fundo && (!entradaEsperada || e.id === entradaEsperada.id));
  if (indice < 0) return null;
  return pilhaFocoModais.splice(indice, 1)[0];
}

function destinoFallbackFoco() {
  // Quando o abridor sumiu (cartão excluído, tela vazia que fechou,
  // volta ao login), o foco pousa num controle estável da tela atual
  // em vez de ficar perdido no body.
  const login = document.querySelector("#tela-login");
  if (login && !login.hidden) {
    const btn = document.querySelector("#btn-mostrar-email") ||
      document.querySelector("#btn-login-google");
    return btn && elementoVisivelParaFoco(btn) ? btn : null;
  }
  const app = document.querySelector(".app");
  if (app && !app.hidden) {
    const seletor = document.querySelector("#seletor-quadros");
    return seletor && elementoVisivelParaFoco(seletor) ? seletor : null;
  }
  return null;
}

function resolverDestinoRetornoFoco(retorno) {
  let destino = retorno || null;
  // O quadro é redesenhado ao fechar o detalhe: o cartão abridor pode
  // ter sido substituído por um elemento novo com o mesmo id.
  if (destino && !destino.isConnected && destino.dataset && destino.dataset.cartaoId) {
    destino = document.querySelector('[data-cartao-id="' + destino.dataset.cartaoId + '"]');
  }
  if (!destino || !destino.isConnected) return destinoFallbackFoco();
  // No celular a sidebar fecha ao abrir Configurações: devolver o
  // foco para dentro dela (fora da tela) esconderia o foco — pousa
  // no botão que reabre o menu lateral. No desktop esse botão é
  // display:none e o retorno é o próprio item da sidebar.
  const sidebar = destino.closest ? destino.closest(".sidebar") : null;
  if (sidebar && !sidebar.classList.contains("aberta")) {
    const btnMenu = document.querySelector("#btn-menu-lateral");
    if (btnMenu && elementoVisivelParaFoco(btnMenu)) return btnMenu;
  }
  return elementoVisivelParaFoco(destino) ? destino : destinoFallbackFoco();
}

function registrarFechamentoModal(fundo, entradaEsperada, opcoes) {
  const entrada = removerRegistroModal(fundo, entradaEsperada);
  if (!entrada) return false;
  const atual = entradaModalAtual();
  if (atual) {
    // Outro modal continua aberto: o foco fica dentro dele.
    if (!atual.fundo.contains(document.activeElement)) {
      focarPrimeiroModal(atual.fundo);
    }
    return true;
  }
  if (opcoes && opcoes.somenteSeFocoPerdido) {
    // Fechamento assíncrono (animação/recarga do cartão): se a pessoa
    // já levou o foco para um controle válido fora do modal, não
    // roubar o foco de volta.
    const ativo = document.activeElement;
    if (ativo && ativo !== document.body && ativo.isConnected &&
        !fundo.contains(ativo) && elementoVisivelParaFoco(ativo)) {
      return true;
    }
  }
  const destino = resolverDestinoRetornoFoco(entrada.retorno);
  if (destino) destino.focus();
  return true;
}

function focarPrimeiroModal(fundo) {
  const focaveis = elementosFocaveisModal(fundo);
  if (focaveis.length > 0) focaveis[0].focus();
  return focaveis.length > 0;
}

function focarPrimeiroModalSeFocoFora(fundo) {
  if (!fundo || !fundo.classList.contains("aberto")) return false;
  if (fundo.contains(document.activeElement)) return false;
  return focarPrimeiroModal(fundo);
}

function prenderFocoModal(ev) {
  if (!ev || ev.key !== "Tab" || ev.altKey || ev.ctrlKey || ev.metaKey) return false;
  const atual = entradaModalAtual();
  if (!atual) return false;
  const focaveis = elementosFocaveisModal(atual.fundo);
  if (focaveis.length === 0) {
    ev.preventDefault();
    return true;
  }
  const indice = focaveis.indexOf(document.activeElement);
  if (indice === -1) {
    // Foco fora do modal (ou num elemento não focável dele): o Tab
    // traz de volta para dentro, na ponta correspondente.
    ev.preventDefault();
    (ev.shiftKey ? focaveis[focaveis.length - 1] : focaveis[0]).focus();
    return true;
  }
  if (ev.shiftKey && indice === 0) {
    ev.preventDefault();
    focaveis[focaveis.length - 1].focus();
    return true;
  }
  if (!ev.shiftKey && indice === focaveis.length - 1) {
    ev.preventDefault();
    focaveis[0].focus();
    return true;
  }
  return false; // meio do modal: a ordem natural do Tab segue
}
/* [fim-armadilha-foco-modal] */

// A sessão viaja no cookie HttpOnly `fluxo_sessao` (lote 3): o fetch
// manda o cookie com `credentials: "include"` e NUNCA envia o header
// de autenticação — o token não pode ser lido por JS.
/* ------------------------- Modo demonstração -------------------------
   Demonstração pública do Fluxo (portfólio): entra sem login, sem
   código e sem nenhuma API paga. Os dados vivem só no navegador
   (memória + localStorage["fluxo-demo-v1"]) e NENHUMA chamada a
   /api/* acontece em demonstração — o backend não é tocado nem
   chamado. O fundo da página não muda: é o mesmo fundo de
   bolhas/mármore laranja já embutido neste arquivo. */
const CHAVE_DEMO = "fluxo-demo-v1";
let modoDemonstracao = false;
let demoEstado = null;
let demoProximoId = 1000;

const DEMO_COLUNAS_CONSULTORIO = ["Agendado", "Triagem", "Em consulta", "Concluído", "Cancelado"];
const DEMO_COLUNAS_BRANCO = ["A fazer", "Em andamento", "Concluído"];

function demoId() { demoProximoId += 1; return demoProximoId; }

function demoDataIso(diasDepois) {
  const d = new Date();
  d.setDate(d.getDate() + diasDepois);
  return d.getFullYear() + "-" + String(d.getMonth() + 1).padStart(2, "0") + "-" + String(d.getDate()).padStart(2, "0");
}

function demoCartao(titulo, descricao, prioridade, diasPrazo, subtarefas, comentarios) {
  const subs = (subtarefas || []).map((s) => ({ id: demoId(), titulo: s[0], concluida: !!s[1] }));
  const coms = (comentarios || []).map((c, i) => ({ id: demoId(), texto: c, createdAt: Date.now() - (i + 1) * 3600000 }));
  return {
    id: demoId(), titulo, descricao, prioridade,
    dataLimite: (diasPrazo === null || diasPrazo === undefined) ? null : demoDataIso(diasPrazo),
    posicao: 0, createdAt: Date.now(),
    subtarefasTotal: subs.length,
    subtarefasConcluidas: subs.filter((s) => s.concluida).length,
    sinalizado: false, concluido: false, arquivado: false,
    subtarefas: subs, comentarios: coms, anexos: [],
  };
}

function demoMontarColunas(nomes) {
  return nomes.map((nome, i) => ({ id: demoId(), nome, posicao: i, cartoes: [] }));
}

function demoEstadoInicial() {
  demoProximoId = 1000;
  const colunas = demoMontarColunas(DEMO_COLUNAS_CONSULTORIO);
  const porNome = {};
  for (const c of colunas) porNome[c.nome] = c;
  const por = (nomeColuna, cartao) => { cartao.posicao = porNome[nomeColuna].cartoes.length; porNome[nomeColuna].cartoes.push(cartao); };
  por("Agendado", demoCartao("Maria Silva — Retorno cardiologia", "Retorno de 6 meses. Trazer exames de sangue e ECG.", "alta", 0, [["Confirmar convênio", true], ["Imprimir guia de retorno", false]], ["Paciente prefere atendimento pela manhã."]));
  por("Agendado", demoCartao("João Pedro — Consulta de rotina", "Check-up anual. Atualizar a carteirinha de vacinação.", "media", 1, [["Separar prontuário", true]], []));
  por("Triagem", demoCartao("Ana Souza — Triagem pré-consulta", "Aferir pressão e temperatura antes da consulta.", "media", 0, [["Aferir pressão", true], ["Registrar temperatura", true]], ["Chegou 15 minutos antes do horário."]));
  por("Triagem", demoCartao("Carlos Lima — Exame de sangue", "Jejum de 12 horas confirmado pelo paciente.", "baixa", 2, [["Confirmar jejum", false]], []));
  por("Em consulta", demoCartao("Fernanda Alves — Consulta pediátrica", "Acompanhante: mãe. Levar a caderneta de saúde.", "alta", 0, [["Medir peso e altura", false]], ["Primeira consulta no consultório."]));
  por("Concluído", demoCartao("Roberto Dias — Retorno ortopedia", "Alta da fisioterapia. Retorno em 3 meses.", "baixa", null, [["Enviar resumo ao médico", true]], []));
  por("Cancelado", demoCartao("Patrícia Gomes — Consulta cancelada", "Paciente remarcou para a próxima semana.", "baixa", null, [], ["Remarcar na agenda da próxima semana."]));
  const quadro = { id: demoId(), nome: "Consultório Médico", cor: "#1d6b96", arquivado: false, createdAt: Date.now(), colunas };
  return { quadros: [quadro] };
}

function demoClonar(o) { return JSON.parse(JSON.stringify(o)); }

function demoSalvar() {
  try { localStorage.setItem(CHAVE_DEMO, JSON.stringify(demoEstado)); } catch (e) { /* sem storage */ }
}

function demoEstadoValido(e) {
  if (!e || !Array.isArray(e.quadros) || e.quadros.length === 0) return false;
  for (const q of e.quadros) {
    if (!Array.isArray(q.colunas)) return false;
    for (const c of q.colunas) if (!Array.isArray(c.cartoes)) return false;
  }
  return true;
}

function demoSincronizarIds() {
  let max = 1000;
  const ver = (v) => { if (typeof v === "number" && v > max) max = v; };
  for (const q of demoEstado.quadros) {
    ver(q.id);
    for (const col of q.colunas) {
      ver(col.id);
      for (const k of col.cartoes) {
        ver(k.id);
        for (const s of (k.subtarefas || [])) ver(s.id);
        for (const c of (k.comentarios || [])) ver(c.id);
      }
    }
  }
  demoProximoId = max;
}

function demoCarregar() {
  try {
    const salvo = JSON.parse(localStorage.getItem(CHAVE_DEMO) || "null");
    if (demoEstadoValido(salvo)) {
      demoEstado = salvo;
      demoSincronizarIds();
      return demoEstado;
    }
  } catch (e) { /* estado inválido: recria */ }
  demoEstado = demoEstadoInicial();
  demoSalvar();
  return demoEstado;
}

function demoResumoQuadro(q) {
  let total = 0;
  // Igual ao backend: só cartões não arquivados entram no total.
  for (const col of q.colunas) total += col.cartoes.filter((k) => !k.arquivado).length;
  return { id: q.id, nome: q.nome, cor: q.cor, arquivado: q.arquivado, totalCartoes: total };
}

function demoResumos(arquivados) {
  return demoEstado.quadros.filter((q) => !!q.arquivado === !!arquivados).map(demoResumoQuadro);
}

function demoAcharQuadro(id) {
  return demoEstado.quadros.find((q) => q.id === Number(id)) || null;
}

function demoAcharColuna(id) {
  for (const q of demoEstado.quadros) {
    const col = q.colunas.find((c) => c.id === Number(id));
    if (col) return { quadro: q, coluna: col };
  }
  return null;
}

function demoAcharCartao(id) {
  for (const q of demoEstado.quadros) {
    for (const col of q.colunas) {
      const cartao = col.cartoes.find((k) => k.id === Number(id));
      if (cartao) return { quadro: q, coluna: col, cartao };
    }
  }
  return null;
}

function demoAcharSubtarefa(id) {
  for (const q of demoEstado.quadros) {
    for (const col of q.colunas) {
      for (const k of col.cartoes) {
        const s = (k.subtarefas || []).find((x) => x.id === Number(id));
        if (s) return { cartao: k, subtarefa: s };
      }
    }
  }
  return null;
}

function demoAcharComentario(id) {
  for (const q of demoEstado.quadros) {
    for (const col of q.colunas) {
      for (const k of col.cartoes) {
        const c = (k.comentarios || []).find((x) => x.id === Number(id));
        if (c) return { cartao: k, comentario: c };
      }
    }
  }
  return null;
}

function demoRecalcularCartao(k) {
  const subs = k.subtarefas || [];
  k.subtarefasTotal = subs.length;
  k.subtarefasConcluidas = subs.filter((s) => s.concluida).length;
}

function demoReordenar(lista) {
  lista.forEach((item, i) => { item.posicao = i; });
}

function demoErroIndisponivel() {
  throw new Error("Recurso indisponível na demonstração.");
}

/* Shim local: responde às mesmas rotas que o frontend já chama, com
   os mesmos formatos de resposta — sem nenhum fetch ao servidor. */
async function apiLocal(caminho, metodo = "GET", corpo) {
  if (caminho.indexOf("/api/auth") === 0 || caminho.indexOf("/api/anexos") === 0 || caminho.indexOf("/anexos") !== -1) demoErroIndisponivel();
  if (caminho === "/api/quadros" && metodo === "GET") return demoResumos(false).map(demoClonar);
  if (caminho === "/api/quadros/arquivados" && metodo === "GET") return demoResumos(true).map(demoClonar);
  if (caminho === "/api/quadros" && metodo === "POST") {
    const nomes = (corpo && corpo.modelo === "consultorio") ? DEMO_COLUNAS_CONSULTORIO : DEMO_COLUNAS_BRANCO;
    const q = { id: demoId(), nome: (corpo && corpo.nome) || "Novo quadro", cor: (corpo && corpo.cor) || "#1d6b96", arquivado: false, createdAt: Date.now(), colunas: demoMontarColunas(nomes) };
    demoEstado.quadros.push(q);
    demoSalvar();
    return demoClonar(q);
  }
  let m = caminho.match(/^\/api\/quadros\/(\d+)$/);
  if (m) {
    const q = demoAcharQuadro(m[1]);
    if (!q) throw new Error("Quadro não encontrado.");
    if (metodo === "GET") {
      // Igual ao backend: cartões arquivados não aparecem no quadro.
      const copia = demoClonar(q);
      for (const col of copia.colunas) col.cartoes = col.cartoes.filter((k) => !k.arquivado);
      return copia;
    }
    if (metodo === "PUT") {
      if (corpo && corpo.nome !== undefined) q.nome = corpo.nome;
      if (corpo && corpo.cor !== undefined) q.cor = corpo.cor;
      if (corpo && corpo.arquivado !== undefined) q.arquivado = !!corpo.arquivado;
      demoSalvar();
      return demoClonar(q);
    }
    if (metodo === "DELETE") {
      demoEstado.quadros = demoEstado.quadros.filter((x) => x.id !== q.id);
      demoSalvar();
      return null;
    }
  }
  m = caminho.match(/^\/api\/quadros\/(\d+)\/duplicar$/);
  if (m && metodo === "POST") {
    const origem = demoAcharQuadro(m[1]);
    if (!origem) throw new Error("Quadro não encontrado.");
    const copia = demoClonar(origem);
    copia.id = demoId();
    copia.nome = origem.nome + " (cópia)";
    copia.arquivado = false;
    copia.createdAt = Date.now();
    for (const col of copia.colunas) {
      col.id = demoId();
      for (const k of col.cartoes) {
        k.id = demoId();
        for (const s of (k.subtarefas || [])) s.id = demoId();
        for (const c of (k.comentarios || [])) c.id = demoId();
      }
    }
    demoEstado.quadros.push(copia);
    demoSalvar();
    return demoClonar(copia);
  }
  m = caminho.match(/^\/api\/quadros\/(\d+)\/colunas$/);
  if (m && metodo === "POST") {
    const q = demoAcharQuadro(m[1]);
    if (!q) throw new Error("Quadro não encontrado.");
    const col = { id: demoId(), nome: (corpo && corpo.nome) || "Nova lista", posicao: q.colunas.length, cartoes: [] };
    q.colunas.push(col);
    demoSalvar();
    return demoClonar(col);
  }
  m = caminho.match(/^\/api\/colunas\/(\d+)$/);
  if (m) {
    const achado = demoAcharColuna(m[1]);
    if (!achado) throw new Error("Lista não encontrada.");
    if (metodo === "PUT") {
      if (corpo && corpo.nome !== undefined) achado.coluna.nome = corpo.nome;
      if (corpo && corpo.posicao !== undefined) {
        const lista = achado.quadro.colunas;
        lista.splice(lista.indexOf(achado.coluna), 1);
        lista.splice(Math.max(0, Math.min(lista.length, Number(corpo.posicao))), 0, achado.coluna);
        demoReordenar(lista);
      }
      demoSalvar();
      return demoClonar(achado.coluna);
    }
    if (metodo === "DELETE") {
      achado.quadro.colunas = achado.quadro.colunas.filter((c) => c.id !== achado.coluna.id);
      demoReordenar(achado.quadro.colunas);
      demoSalvar();
      return null;
    }
  }
  m = caminho.match(/^\/api\/colunas\/(\d+)\/cartoes$/);
  if (m && metodo === "POST") {
    const achado = demoAcharColuna(m[1]);
    if (!achado) throw new Error("Lista não encontrada.");
    const cartao = demoCartao((corpo && corpo.titulo) || "Novo cartão", "", "media", null, [], []);
    cartao.posicao = achado.coluna.cartoes.length;
    achado.coluna.cartoes.push(cartao);
    demoSalvar();
    return demoClonar(cartao);
  }
  m = caminho.match(/^\/api\/cartoes\/(\d+)\/mover$/);
  if (m && metodo === "PUT") {
    const achado = demoAcharCartao(m[1]);
    if (!achado) throw new Error("Cartão não encontrado.");
    const destino = demoAcharColuna(corpo.colunaId);
    if (!destino) throw new Error("Lista não encontrada.");
    achado.coluna.cartoes = achado.coluna.cartoes.filter((k) => k.id !== achado.cartao.id);
    demoReordenar(achado.coluna.cartoes);
    destino.coluna.cartoes.splice(Math.max(0, Math.min(destino.coluna.cartoes.length, Number(corpo.posicao))), 0, achado.cartao);
    demoReordenar(destino.coluna.cartoes);
    demoSalvar();
    return demoClonar(achado.cartao);
  }
  m = caminho.match(/^\/api\/cartoes\/(\d+)$/);
  if (m) {
    const achado = demoAcharCartao(m[1]);
    if (!achado) throw new Error("Cartão não encontrado.");
    if (metodo === "GET") return demoClonar(achado.cartao);
    if (metodo === "PUT") {
      const k = achado.cartao;
      if (corpo && corpo.titulo !== undefined) k.titulo = corpo.titulo;
      if (corpo && corpo.descricao !== undefined) k.descricao = corpo.descricao;
      if (corpo && corpo.prioridade !== undefined) k.prioridade = corpo.prioridade;
      if (corpo && corpo.removerDataLimite) k.dataLimite = null;
      else if (corpo && corpo.dataLimite !== undefined) k.dataLimite = corpo.dataLimite;
      demoSalvar();
      return demoClonar(k);
    }
    if (metodo === "DELETE") {
      achado.coluna.cartoes = achado.coluna.cartoes.filter((x) => x.id !== achado.cartao.id);
      demoReordenar(achado.coluna.cartoes);
      demoSalvar();
      return null;
    }
  }
  m = caminho.match(/^\/api\/cartoes\/(\d+)\/subtarefas$/);
  if (m && metodo === "POST") {
    const achado = demoAcharCartao(m[1]);
    if (!achado) throw new Error("Cartão não encontrado.");
    const s = { id: demoId(), titulo: (corpo && corpo.titulo) || "", concluida: false };
    achado.cartao.subtarefas = achado.cartao.subtarefas || [];
    achado.cartao.subtarefas.push(s);
    demoRecalcularCartao(achado.cartao);
    demoSalvar();
    return demoClonar(s);
  }
  m = caminho.match(/^\/api\/subtarefas\/(\d+)\/alternar$/);
  if (m && metodo === "PUT") {
    const achado = demoAcharSubtarefa(m[1]);
    if (!achado) throw new Error("Subtarefa não encontrada.");
    achado.subtarefa.concluida = !achado.subtarefa.concluida;
    demoRecalcularCartao(achado.cartao);
    demoSalvar();
    return demoClonar(achado.subtarefa);
  }
  m = caminho.match(/^\/api\/subtarefas\/(\d+)$/);
  if (m) {
    const achado = demoAcharSubtarefa(m[1]);
    if (!achado) throw new Error("Subtarefa não encontrada.");
    if (metodo === "PUT") {
      if (corpo && corpo.titulo !== undefined) achado.subtarefa.titulo = corpo.titulo;
      demoSalvar();
      return demoClonar(achado.subtarefa);
    }
    if (metodo === "DELETE") {
      achado.cartao.subtarefas = achado.cartao.subtarefas.filter((x) => x.id !== achado.subtarefa.id);
      demoRecalcularCartao(achado.cartao);
      demoSalvar();
      return null;
    }
  }
  m = caminho.match(/^\/api\/cartoes\/(\d+)\/comentarios$/);
  if (m && metodo === "POST") {
    const achado = demoAcharCartao(m[1]);
    if (!achado) throw new Error("Cartão não encontrado.");
    const c = { id: demoId(), texto: (corpo && corpo.texto) || "", createdAt: Date.now() };
    achado.cartao.comentarios = achado.cartao.comentarios || [];
    achado.cartao.comentarios.push(c);
    demoSalvar();
    return demoClonar(c);
  }
  m = caminho.match(/^\/api\/comentarios\/(\d+)$/);
  if (m && metodo === "DELETE") {
    const achado = demoAcharComentario(m[1]);
    if (!achado) throw new Error("Comentário não encontrado.");
    achado.cartao.comentarios = achado.cartao.comentarios.filter((x) => x.id !== achado.comentario.id);
    demoSalvar();
    return null;
  }
  // Cartões arquivados do quadro (Fase 1, migração v8).
  m = caminho.match(/^\/api\/quadros\/(\d+)\/cartoes-arquivados$/);
  if (m && metodo === "GET") {
    const q = demoAcharQuadro(m[1]);
    if (!q) throw new Error("Quadro não encontrado.");
    const lista = [];
    for (const col of q.colunas) for (const k of col.cartoes) if (k.arquivado) lista.push(demoClonar(k));
    return lista;
  }
  // Estado do cartão (Fase 1, migração v8): sinalizar, concluir, arquivar.
  m = caminho.match(/^\/api\/cartoes\/(\d+)\/estado$/);
  if (m && metodo === "PUT") {
    const achado = demoAcharCartao(m[1]);
    if (!achado) throw new Error("Cartão não encontrado.");
    const k = achado.cartao;
    if (corpo && corpo.sinalizado !== undefined) k.sinalizado = !!corpo.sinalizado;
    if (corpo && corpo.concluido !== undefined) k.concluido = !!corpo.concluido;
    if (corpo && corpo.arquivado !== undefined) k.arquivado = !!corpo.arquivado;
    demoSalvar();
    return demoClonar(k);
  }
  demoErroIndisponivel();
}

async function entrarDemonstracao() {
  demoEstado = demoCarregar();
  modoDemonstracao = true;
  entrarNoApp({ nome: "Visitante", email: "demonstracao@fluxo.app" });
  document.querySelector(".app").classList.add("modo-demonstracao");
  await carregarQuadrosDemo();
}

async function carregarQuadrosDemo() {
  quadros = demoResumos(false).map(demoClonar);
  renderizarSeletor();
  const alvo = quadros[0];
  if (alvo) {
    await abrirQuadro(alvo.id);
    // Link direto de cartão (?quadro=X&cartao=Y): abre o detalhe do
    // cartão depois de abrir o quadro — é o link que "Copiar link"
    // do menu do cartão gera.
    const cartaoParam = new URLSearchParams(location.search).get("cartao");
    if (cartaoParam && quadro) {
      const existe = quadro.colunas.some((c) => c.cartoes.some((k) => String(k.id) === cartaoParam));
      if (existe) abrirModalCartao(Number(cartaoParam));
    }
  } else mostrarVazio();
  atualizarSino();
}

function sairDemonstracao() {
  modoDemonstracao = false;
  usuarioAtual = null;
  quadro = null; quadros = [];
  document.querySelector(".app").classList.remove("modo-demonstracao");
  try { localStorage.removeItem("fluxo-quadro-atual"); } catch (e) { /* sem storage */ }
  mostrarLogin();
}

async function api(caminho, metodo = "GET", corpo) {
  // Em demonstração, nada vai ao servidor: o shim local responde tudo.
  if (modoDemonstracao) return apiLocal(caminho, metodo, corpo);
  const res = await fetch(caminho, {
    method: metodo,
    headers: { "Content-Type": "application/json" },
    credentials: "include",
    body: corpo ? JSON.stringify(corpo) : undefined,
  });
  if (res.status === 401) {
    // Sessão expirou ou cookie ausente: volta para a tela de login.
    mostrarLogin();
    const erro = new Error("Sessão expirada. Faça login novamente.");
    erro.sessaoExpirada = true;
    throw erro;
  }
  if (res.status === 204) return null;
  const dados = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(dados.erro || ("Erro " + res.status));
  return dados;
}

/* ------------------------- Autenticação ------------------------- */

// Sem token no localStorage: a sessão NÃO vive aqui (lote 3) — só no
// cookie HttpOnly. O localStorage continua guardando o tema, a visão
// e o quadro atual, que não são sessão.
let usuarioAtual = null;
let authConfig = { google: false, email: false };
let emailEmVerificacao = "";
const CHAVE_ULTIMO_ACESSO = "fluxo-ultimo-acesso";
const CHAVE_ULTIMO_ACESSO_PENDENTE = "fluxo-ultimo-acesso-pendente";

/** Guarda só o método ("google" ou "email") para a etiqueta
    "Último acesso" — nunca e-mail, nome ou outro identificador. */
function registrarUltimoAcesso(metodo) {
  if (metodo !== "google" && metodo !== "email") return;
  try { localStorage.setItem(CHAVE_ULTIMO_ACESSO, metodo); } catch (e) { /* sem storage */ }
  atualizarUltimoAcesso();
}

function atualizarUltimoAcesso() {
  let metodo = "";
  try { metodo = localStorage.getItem(CHAVE_ULTIMO_ACESSO) || ""; } catch (e) { /* sem storage */ }
  $("#ultimo-acesso-google").hidden = metodo !== "google";
  $("#ultimo-acesso-email").hidden = metodo !== "email";
  $("#btn-login-google").setAttribute(
    "aria-label",
    metodo === "google" ? "Continuar com Google, último acesso" : "Continuar com Google"
  );
  $("#btn-mostrar-email").setAttribute(
    "aria-label",
    metodo === "email" ? "Entrar com senha, último acesso" : "Entrar com senha"
  );
}

function animarRevelacaoLogin(el) {
  if (!el) return;
  el.classList.remove("login-revelar");
  void el.offsetWidth;
  el.classList.add("login-revelar");
}

function mostrarAcoesLogin(focarEmail = false) {
  $("#login-acoes").hidden = false;
  $("#login-formulario-email").hidden = true;
  $("#btn-mostrar-email").setAttribute("aria-expanded", "false");
  atualizarUltimoAcesso();
  animarRevelacaoLogin($("#login-acoes"));
  if (focarEmail) $("#btn-mostrar-email").focus();
}

function mostrarFormularioEmail() {
  $("#login-acoes").hidden = true;
  $("#login-formulario-email").hidden = false;
  $("#btn-mostrar-email").setAttribute("aria-expanded", "true");
  mostrarErroLogin("");
  animarRevelacaoLogin($("#login-formulario-email"));
  $("#login-email").focus();
}

/** Chamadas de auth (sem token): o 401 aqui é erro de login, não expiração.
    O login/verificar devolvem a sessão em cookie HttpOnly — o fetch
    precisa de `credentials: "include"` para aceitar o Set-Cookie. */
async function apiAuth(caminho, metodo = "POST", corpo) {
  if (modoDemonstracao) throw new Error("Recurso indisponível na demonstração.");
  const res = await fetch(caminho, {
    method: metodo,
    headers: { "Content-Type": "application/json" },
    credentials: "include",
    body: corpo ? JSON.stringify(corpo) : undefined,
  });
  if (res.status === 204) return null;
  const dados = await res.json().catch(() => ({}));
  if (!res.ok) {
    const erro = new Error(dados.erro || ("Erro " + res.status));
    erro.status = res.status;
    throw erro;
  }
  return dados;
}

function mostrarLogin() {
  $("#tela-login").hidden = false;
  document.querySelector(".app").hidden = true;
  mostrarPainelLogin("login");
}

function mostrarPainelLogin(nome, opcoes = {}) {
  for (const id of ["painel-login", "painel-criar-conta", "painel-verificar", "painel-esqueci", "painel-redefinir"]) {
    $("#" + id).hidden = id !== "painel-" + nome;
  }
  mostrarErroLogin("");
  if (nome === "login") {
    if (opcoes.mostrarFormularioEmail) {
      $("#login-acoes").hidden = true;
      $("#login-formulario-email").hidden = false;
      $("#btn-mostrar-email").setAttribute("aria-expanded", "true");
      atualizarUltimoAcesso();
      animarRevelacaoLogin($("#login-formulario-email"));
    } else {
      mostrarAcoesLogin();
    }
  } else {
    animarRevelacaoLogin($("#painel-" + nome));
  }
}

function mostrarErroLogin(msg) {
  const el = $("#login-erro");
  el.textContent = msg || "";
  el.classList.toggle("visivel", !!msg);
}

function entrarNoApp(usuario) {
  usuarioAtual = usuario;
  $("#tela-login").hidden = true;
  document.querySelector(".app").hidden = false;
  animarTrocaDeTela();
  if (usuario) {
    // O perfil mostra o nome real da sessão — nunca um nome fixo.
    const nome = (usuario.nome || "").trim() || usuario.email;
    $("#perfil-nome").textContent = nome;
    const partes = nome.trim().split(/\s+/);
    const iniciais = ((partes[0] || "").charAt(0) + (partes[1] || "").charAt(0)).toUpperCase();
    $("#perfil-avatar").textContent = iniciais || "FL";
  }
}

function mensagemErroGoogle(erro, provedor) {
  switch (erro) {
    case "google-cancelado": return "O login com Google foi cancelado.";
    case "google-sessao-invalida": return "A sessão do Google expirou. Tente entrar de novo.";
    case "google-nao-configurado": return "O login com Google não está configurado no servidor.";
    case "google-email-nao-verificado": return "O Google não confirmou este e-mail. Verifique-o na sua conta Google e tente de novo.";
    case "conta-outro-login": return "Este e-mail já tem conta com " + (provedor === "email" ? "e-mail e senha" : provedor) + ". Entre pelo método original.";
    default: return "Não foi possível entrar com o Google.";
  }
}

async function iniciarApp() {
  // Callback do Google: só o erro volta no fragmento (#erro=...). A
  // sessão já veio no cookie HttpOnly do redirect — nada de token no fragmento.
  const hash = new URLSearchParams(location.hash.slice(1));
  const erroHash = hash.get("erro");
  if (erroHash) {
    history.replaceState(null, "", location.pathname + location.search);
  }
  try {
    authConfig = await apiAuth("/api/auth/config", "GET");
  } catch (e) { authConfig = { google: false, email: false }; }
  $("#btn-login-google").disabled = !authConfig.google;
  $("#aviso-google").hidden = authConfig.google;
  $("#aviso-email").hidden = authConfig.email;
  if (erroHash) {
    try { sessionStorage.removeItem(CHAVE_ULTIMO_ACESSO_PENDENTE); } catch (e) { /* sem storage */ }
    mostrarLogin();
    mostrarErroLogin(mensagemErroGoogle(erroHash, hash.get("provedor")));
    return;
  }
  try {
    // Sem cookie de sessão o /eu dá 401 e o api() mostra o login.
    const usuario = await api("/api/auth/eu");
    try {
      if (sessionStorage.getItem(CHAVE_ULTIMO_ACESSO_PENDENTE) === "google") {
        registrarUltimoAcesso("google");
      }
      sessionStorage.removeItem(CHAVE_ULTIMO_ACESSO_PENDENTE);
    } catch (e) { /* sem storage */ }
    entrarNoApp(usuario);
    await carregarQuadros();
  } catch (e) {
    // No 401 o api() já mostrou o login; nos outros erros (rede),
    // mostra o login com a mensagem.
    if (!e.sessaoExpirada) { mostrarLogin(); mostrarErroLogin(e.message || "Não foi possível entrar."); }
  }
}

async function fazerLogin() {
  const email = $("#login-email").value.trim().toLowerCase();
  const senha = $("#login-senha").value;
  if (!email || !senha) { mostrarErroLogin("Informe o e-mail e a senha"); return; }
  try {
    const sessao = await apiAuth("/api/auth/login", "POST", { email, senha });
    registrarUltimoAcesso("email");
    entrarNoApp(sessao.usuario);
    await carregarQuadros();
  } catch (e) {
    if (e.status === 403) {
      // E-mail não verificado: vai para a verificação (o login NÃO
      // reenvia código sozinho — o 403 orienta o botão "Reenviar código").
      emailEmVerificacao = email;
      $("#texto-verificar").textContent = "Sua conta ainda não foi verificada. Digite o código de 6 dígitos enviado para " + email + " ou peça outro código pelo botão Reenviar código";
      mostrarPainelLogin("verificar");
    } else {
      mostrarErroLogin(e.message || "Não foi possível entrar.");
    }
  }
}

async function criarConta() {
  const nome = $("#cadastro-nome").value.trim();
  const email = $("#cadastro-email").value.trim().toLowerCase();
  const senha = $("#cadastro-senha").value;
  if (!email || !senha) { mostrarErroLogin("Informe o e-mail e a senha"); return; }
  if (!$("#cadastro-aceite").checked) {
    mostrarErroLogin("Para criar a conta, aceite os Termos de Serviço e a Política de Privacidade");
    $("#cadastro-aceite").focus();
    return;
  }
  try {
    await apiAuth("/api/auth/registrar", "POST", { email, senha, nome: nome || undefined, aceiteTermos: true });
    emailEmVerificacao = email;
    // Texto neutro de propósito: a resposta do /registrar é genérica
    // (anti-enumeração) e NÃO confirma que o código foi enviado. Se
    // ele não chegar, o botão Reenviar código avisa a falha na hora.
    $("#texto-verificar").textContent = "Se o e-mail estiver correto, você receberá um código de 6 dígitos em " + email + ". Digite-o abaixo para verificar sua conta. Se não chegar em alguns minutos, use o botão Reenviar código";
    mostrarPainelLogin("verificar");
    toast("Confira seu e-mail para ver o código de verificação");
  } catch (e) { mostrarErroLogin(e.message || "Não foi possível criar a conta."); }
}

async function verificarCodigo() {
  const codigo = $("#codigo-verificacao").value.trim();
  if (codigo.length !== 6) { mostrarErroLogin("Digite o código de 6 dígitos"); return; }
  try {
    const sessao = await apiAuth("/api/auth/verificar", "POST", { email: emailEmVerificacao, codigo });
    registrarUltimoAcesso("email");
    entrarNoApp(sessao.usuario);
    await carregarQuadros();
  } catch (e) { mostrarErroLogin(e.message || "Código inválido ou expirado."); }
}

async function reenviarCodigo() {
  try {
    await apiAuth("/api/auth/reenviar-codigo", "POST", { email: emailEmVerificacao });
    toast("Novo código enviado");
  } catch (e) {
    // 502 = o servidor não conseguiu enviar: avisa claramente, sem
    // deixar o usuário esperando um código que nunca chega.
    if (e.status === 502) {
      mostrarErroLogin("O código não pôde ser enviado agora. Tente de novo em alguns minutos.");
    } else {
      mostrarErroLogin(e.message || "Não foi possível reenviar o código.");
    }
  }
}

async function pedirRedefinicao() {
  const email = $("#esqueci-email").value.trim().toLowerCase();
  if (!email) { mostrarErroLogin("Informe o e-mail da conta"); return; }
  try {
    await apiAuth("/api/auth/esqueci-senha", "POST", { email });
    emailEmVerificacao = email;
    $("#texto-redefinir").textContent = "Se a conta existir, você receberá um código de 6 dígitos em " + email + ". Digite-o abaixo com a senha nova";
    mostrarPainelLogin("redefinir");
  } catch (e) { mostrarErroLogin(e.message || "Não foi possível enviar o código."); }
}

async function redefinirSenha() {
  const codigo = $("#redefinir-codigo").value.trim();
  const novaSenha = $("#redefinir-senha").value;
  if (codigo.length !== 6 || !novaSenha) { mostrarErroLogin("Informe o código e a senha nova"); return; }
  try {
    await apiAuth("/api/auth/redefinir-senha", "POST", { email: emailEmVerificacao, codigo, novaSenha });
    mostrarPainelLogin("login", { mostrarFormularioEmail: true });
    toast("Senha redefinida. Entre com a senha nova");
  } catch (e) { mostrarErroLogin(e.message || "Não foi possível redefinir a senha."); }
}

async function sair() {
  if (modoDemonstracao) { sairDemonstracao(); return; }
  try { await api("/api/auth/logout", "POST", {}); } catch (e) { /* sai mesmo assim */ }
  usuarioAtual = null;
  quadro = null; quadros = [];
  mostrarLogin();
}

function toast(msg, erro = false) {
  const el = document.createElement("div");
  el.className = "toast" + (erro ? " erro" : "");
  const ok = document.createElement("span");
  ok.className = "marca-ok";
  ok.textContent = erro ? "!" : "✓";
  const txt = document.createElement("span");
  txt.className = "texto";
  txt.textContent = msg;
  const x = document.createElement("button");
  x.type = "button";
  x.className = "fechar";
  x.textContent = "×";
  x.setAttribute("aria-label", "Fechar notificação");
  const remover = () => el.remove();
  x.addEventListener("click", remover);
  el.append(ok, txt, x);
  $("#toasts").appendChild(el);
  setTimeout(remover, 4000);
}

function erroApi(e) { toast(e.message || "Algo deu errado.", true); }

function formatarData(iso) {
  if (!iso) return "";
  const [a, m, d] = iso.split("-");
  return d + "/" + m + "/" + a;
}

function hojeIso() {
  const hoje = new Date();
  return hoje.getFullYear() + "-" + String(hoje.getMonth() + 1).padStart(2, "0") + "-" + String(hoje.getDate()).padStart(2, "0");
}

function estaAtrasado(iso) { return !!iso && iso < hojeIso(); }
function venceHoje(iso) { return !!iso && iso === hojeIso(); }

/** Dias até o prazo (negativo = atrasado), comparando só a data. */
function diasAtePrazo(iso) {
  if (!iso) return null;
  const [a, m, d] = iso.split("-").map(Number);
  const alvo = new Date(a, m - 1, d);
  const hoje = new Date();
  const meiaNoite = new Date(hoje.getFullYear(), hoje.getMonth(), hoje.getDate());
  return Math.round((alvo - meiaNoite) / 86400000);
}

function rotuloPrazo(iso) {
  const dias = diasAtePrazo(iso);
  if (dias === null) return "";
  if (dias < 0) return "Atrasado há " + (-dias) + (dias === -1 ? " dia" : " dias");
  if (dias === 0) return "Hoje";
  if (dias === 1) return "Amanhã";
  return "Em " + dias + " dias";
}

function classePrazo(iso) {
  if (estaAtrasado(iso)) return "prazo atrasado";
  const dias = diasAtePrazo(iso);
  if (dias !== null && dias <= 1) return "prazo vencendo";
  return "prazo";
}

/* ------------------------- Tema claro/escuro ------------------------- */

function aplicarTema(tema) {
  const t = tema === "claro" ? "claro" : "escuro";
  document.documentElement.setAttribute("data-theme", t);
  try { localStorage.setItem("fluxo-tema", t); } catch (e) { /* sem storage */ }
  for (const id of ["#btn-tema-claro", "#btn-tema-claro-modal"]) {
    const b = $(id); if (b) b.classList.toggle("ativo", t === "claro");
  }
  for (const id of ["#btn-tema-escuro", "#btn-tema-escuro-modal"]) {
    const b = $(id); if (b) b.classList.toggle("ativo", t === "escuro");
  }
}

/* ------------------------- Sidebar (mobile) ------------------------- */

function abrirSidebar() {
  $("#sidebar").classList.add("aberta");
  $("#fundo-sidebar").classList.add("aberto");
}
function fecharSidebar() {
  $("#sidebar").classList.remove("aberta");
  $("#fundo-sidebar").classList.remove("aberto");
}

/* ------------------------- Carregamento ------------------------- */

async function carregarQuadros() {
  try {
    quadros = await api("/api/quadros");
  } catch (e) { erroApi(e); quadros = []; }
  renderizarSeletor();
  const param = new URLSearchParams(location.search).get("quadro");
  const salvo = localStorage.getItem("fluxo-quadro-atual");
  const alvo = quadros.find((q) => String(q.id) === param)
    || quadros.find((q) => String(q.id) === salvo)
    || quadros[0];
  if (alvo) {
    await abrirQuadro(alvo.id);
    // Link direto de cartão (?quadro=X&cartao=Y): abre o detalhe do
    // cartão depois de abrir o quadro — é o link que "Copiar link"
    // do menu do cartão gera.
    const cartaoParam = new URLSearchParams(location.search).get("cartao");
    if (cartaoParam && quadro) {
      const existe = quadro.colunas.some((c) => c.cartoes.some((k) => String(k.id) === cartaoParam));
      if (existe) abrirModalCartao(Number(cartaoParam));
    }
  } else mostrarVazio();
  atualizarSino();
}

function renderizarSeletor() {
  seletorEl.innerHTML = "";
  for (const q of quadros) {
    const opt = document.createElement("option");
    opt.value = q.id;
    opt.textContent = q.nome;
    seletorEl.appendChild(opt);
  }
  // Entrada de criação no próprio seletor (a sidebar da referência não
  // tem botão de novo quadro): escolher abre o modal de novo quadro.
  const novo = document.createElement("option");
  novo.value = "__novo__";
  novo.textContent = "＋ Novo quadro";
  seletorEl.appendChild(novo);
  if (quadro) seletorEl.value = String(quadro.id);
}

async function abrirQuadro(id) {
  try {
    // Só troca de quadro anima a tela e a entrada dos cartões;
    // salvar/editar um cartão recarrega o mesmo quadro sem reanimar.
    const mudou = String(id) !== String(ultimoQuadroId);
    quadro = await api("/api/quadros/" + id);
    localStorage.setItem("fluxo-quadro-atual", String(id));
    renderizarSeletor();
    mostrarVisaoQuadros();
    if (mudou) {
      ultimoQuadroId = String(id);
      proximaEntradaCartoes = true;
      animarTrocaDeTela();
    }
    renderizarQuadro();
  } catch (e) { erroApi(e); }
}

function mostrarVazio() {
  quadro = null;
  barraQuadroEl.hidden = true;
  quadroEl.hidden = true;
  listaEl.hidden = true;
  buscaVaziaEl.hidden = true;
  arquivadosEl.hidden = true;
  alternadorEl.hidden = true;
  document.documentElement.style.removeProperty("--cor-quadro");
  vazioEl.hidden = false;
  animarTrocaDeTela();
}

/* ------------------------- Visões: quadros / arquivados ------------------------- */

/* ------------------------- Animações leves (Fase 1) -------------------------
   Comportamento do reel DfkNvnePItL (autor @_code_and_chill_), SÓ as
   animações — nada do visual dele. Ritmo calmo e discreto, sem
   bounce ou pop, e tudo desliga com prefers-reduced-motion. */

function movimentoReduzido() {
  return window.matchMedia("(prefers-reduced-motion: reduce)").matches;
}

/* Pílula da sidebar (slideFill do reel): a borda da frente avança
   primeiro e "estica" a pílula; a de trás a alcança em seguida.
   Duas camadas com clip-path: a interna é a frente (0,36 s), a
   externa é a de trás (0,55 s). A pílula cobre a união do item
   antigo com o novo; o clip recorta o que fica visível. */
let destaqueNavAtual = null; // {top, height} lógicos, relativos ao .nav
function moverDestaqueNav(animar = true) {
  const nav = document.querySelector(".nav");
  const destaque = document.querySelector(".nav-destaque");
  const interno = document.querySelector(".nav-destaque-interno");
  const ativo = nav ? nav.querySelector(".nav-item.ativo") : null;
  if (!nav || !destaque || !interno || !ativo) return;
  const alvoTop = ativo.offsetTop;
  const alvoAlt = ativo.offsetHeight;
  // Sem animação: primeira vez, movimento reduzido ou mesmo item.
  if (!animar || movimentoReduzido() || !destaqueNavAtual) {
    destaque.style.transition = "none";
    interno.style.transition = "none";
    destaque.style.top = alvoTop + "px";
    destaque.style.height = alvoAlt + "px";
    destaque.style.clipPath = "inset(0 0 0 0)";
    interno.style.clipPath = "inset(0 0 0 0)";
    void destaque.offsetWidth; // aplica o salto antes de religar a transição
    destaque.style.transition = "";
    interno.style.transition = "";
    nav.classList.add("com-pilula");
    destaqueNavAtual = { top: alvoTop, height: alvoAlt };
    return;
  }
  const ant = destaqueNavAtual;
  if (ant.top === alvoTop && ant.height === alvoAlt) return;
  const cima = Math.min(ant.top, alvoTop);
  const baixo = Math.max(ant.top + ant.height, alvoTop + alvoAlt);
  const span = baixo - cima;
  destaque.style.top = cima + "px";
  destaque.style.height = span + "px";
  if (alvoTop > ant.top) {
    // Descendo: frente é a borda de baixo, trás é a de cima.
    destaque.style.clipPath = "inset(0 0 0 0)";
    interno.style.clipPath = "inset(0 0 " + (span - ant.height) + "px 0)";
    void destaque.offsetWidth;
    destaque.style.clipPath = "inset(" + (alvoTop - cima) + "px 0 0 0)";
    interno.style.clipPath = "inset(0 0 0 0)";
  } else {
    // Subindo: frente é a borda de cima, trás é a de baixo.
    destaque.style.clipPath = "inset(0 0 0 0)";
    interno.style.clipPath = "inset(" + (ant.top - cima) + "px 0 0 0)";
    void destaque.offsetWidth;
    destaque.style.clipPath = "inset(0 0 " + (span - alvoAlt) + "px 0 0)";
    interno.style.clipPath = "inset(0 0 0 0)";
  }
  nav.classList.add("com-pilula");
  destaqueNavAtual = { top: alvoTop, height: alvoAlt };
}

/* Troca de tela: fade + leve desfoque e deslize (CSS: entrada-tela),
   nunca corte seco. Reinicia a animação a cada chamada. */
function animarTrocaDeTela() {
  if (movimentoReduzido()) return;
  const el = document.querySelector(".principal");
  if (!el) return;
  el.classList.remove("tela-entrando");
  void el.offsetWidth;
  el.classList.add("tela-entrando");
}

/* Entrada dos cartões na abertura de um quadro (consumida por
   renderizarQuadro); o último quadro aberto evita reanimar a
   tela a cada salvamento/edição do mesmo quadro. */
let proximaEntradaCartoes = false;
let ultimoQuadroId = null;

function atualizarNav() {
  $("#nav-quadros").classList.toggle("ativo", visaoAtual === "quadros");
  $("#nav-arquivados").classList.toggle("ativo", visaoAtual === "arquivados");
  $("#nav-config").classList.toggle("ativo", false);
  moverDestaqueNav();
}

function mostrarVisaoQuadros() {
  visaoAtual = "quadros";
  atualizarNav();
  arquivadosEl.hidden = true;
  if (quadro) {
    barraQuadroEl.hidden = false;
    alternadorEl.hidden = false;
  }
}

async function mostrarArquivados() {
  visaoAtual = "arquivados";
  atualizarNav();
  fecharSidebar();
  barraQuadroEl.hidden = true;
  quadroEl.hidden = true;
  listaEl.hidden = true;
  vazioEl.hidden = true;
  buscaVaziaEl.hidden = true;
  alternadorEl.hidden = true;
  arquivadosEl.hidden = false;
  animarTrocaDeTela();
  await renderizarArquivados();
}

async function renderizarArquivados() {
  let lista;
  try {
    lista = await api("/api/quadros/arquivados");
  } catch (e) { erroApi(e); return; }
  const filtrados = buscaTermo
    ? lista.filter((q) => q.nome.toLowerCase().includes(buscaTermo))
    : lista;
  const el = $("#lista-arquivados");
  el.innerHTML = "";
  if (filtrados.length === 0) {
    const msg = document.createElement("p");
    msg.style.textAlign = "center";
    msg.textContent = buscaTermo
      ? "Nenhum quadro arquivado com esse nome."
      : "Nenhum quadro arquivado.";
    el.appendChild(msg);
    return;
  }
  for (const q of filtrados) {
    const linha = document.createElement("div");
    linha.className = "arquivado-linha";
    const dot = document.createElement("span");
    dot.className = "cor-dot";
    dot.style.backgroundColor = q.cor;
    linha.appendChild(dot);
    const nome = document.createElement("span");
    nome.className = "nome";
    nome.textContent = q.nome;
    linha.appendChild(nome);
    const info = document.createElement("span");
    info.className = "info";
    info.textContent = q.totalCartoes + (q.totalCartoes === 1 ? " cartão" : " cartões");
    linha.appendChild(info);
    const btnRestaurar = document.createElement("button");
    btnRestaurar.type = "button";
    btnRestaurar.className = "btn btn-neutro";
    btnRestaurar.textContent = "Restaurar";
    btnRestaurar.addEventListener("click", async () => {
      try {
        await api("/api/quadros/" + q.id, "PUT", { arquivado: false });
        toast("Quadro restaurado.");
        await renderizarArquivados();
        await carregarQuadros();
      } catch (e) { erroApi(e); }
    });
    linha.appendChild(btnRestaurar);
    const btnExcluir = document.createElement("button");
    btnExcluir.type = "button";
    btnExcluir.className = "btn btn-perigo";
    btnExcluir.textContent = "Excluir";
    btnExcluir.addEventListener("click", async () => {
      if (!confirm('Excluir definitivamente o quadro "' + q.nome + '" com todas as listas e cartões?')) return;
      try {
        await api("/api/quadros/" + q.id, "DELETE");
        toast("Quadro excluído definitivamente.");
        await renderizarArquivados();
        await carregarQuadros();
      } catch (e) { erroApi(e); }
    });
    linha.appendChild(btnExcluir);
    el.appendChild(linha);
  }
}

async function arquivarQuadroAtual() {
  if (!quadro) return;
  try {
    await api("/api/quadros/" + quadro.id, "PUT", { arquivado: true });
    toast("Quadro arquivado.");
    localStorage.removeItem("fluxo-quadro-atual");
    await carregarQuadros();
  } catch (e) { erroApi(e); }
}

async function duplicarQuadroAtual() {
  if (!quadro) return;
  try {
    const copia = await api("/api/quadros/" + quadro.id + "/duplicar", "POST");
    toast("Quadro duplicado.");
    await carregarQuadros();
    await abrirQuadro(copia.id);
  } catch (e) { erroApi(e); }
}

/* ------------------------- Busca global ------------------------- */

function cartaoCorresponde(cartao) {
  if (!buscaTermo) return true;
  const campos = [
    cartao.titulo,
    cartao.descricao || "",
    PRIORIDADE_LABEL[cartao.prioridade] || cartao.prioridade,
    cartao.dataLimite || "",
    formatarData(cartao.dataLimite),
  ].join(" ").toLowerCase();
  return campos.includes(buscaTermo);
}

function cartoesVisiveis() {
  if (!quadro) return 0;
  return quadro.colunas.reduce((n, c) => n + c.cartoes.filter(cartaoCorresponde).length, 0);
}

function aplicarBusca() {
  buscaTermo = buscaEl.value.trim().toLowerCase();
  $("#btn-limpar-busca").hidden = !buscaEl.value;
  renderizarResultadosBusca();
  if (visaoAtual === "arquivados") {
    renderizarArquivados();
  } else if (quadro) {
    renderizarQuadro();
  }
}

function renderizarResultadosBusca() {
  const box = $("#resultados-busca");
  box.innerHTML = "";
  if (!buscaTermo) { box.hidden = true; return; }
  const outros = quadros.filter((q) => (!quadro || q.id !== quadro.id) && q.nome.toLowerCase().includes(buscaTermo));
  if (outros.length === 0) { box.hidden = true; return; }
  const rotulo = document.createElement("div");
  rotulo.className = "rotulo";
  rotulo.textContent = "Quadros";
  box.appendChild(rotulo);
  for (const q of outros) {
    const b = document.createElement("button");
    b.type = "button";
    b.textContent = "Abrir quadro: " + q.nome;
    b.addEventListener("click", async () => {
      box.hidden = true;
      limparBusca();
      await abrirQuadro(q.id);
    });
    box.appendChild(b);
  }
  box.hidden = false;
}

function limparBusca() {
  buscaEl.value = "";
  buscaTermo = "";
  $("#btn-limpar-busca").hidden = true;
  $("#resultados-busca").hidden = true;
  if (visaoAtual === "arquivados") renderizarArquivados();
  else if (quadro) renderizarQuadro();
}

/* ------------------------- Render do quadro ------------------------- */

function renderizarQuadro() {
  if (!quadro) { mostrarVazio(); return; }
  vazioEl.hidden = true;
  arquivadosEl.hidden = true;
  barraQuadroEl.hidden = false;
  alternadorEl.hidden = false;
  // A cor do quadro vira variável CSS no <html>: o véu sutil sobre o
  // vidro escuro é feito só com CSS (ver .coluna, .barra-quadro).
  document.documentElement.style.setProperty("--cor-quadro", quadro.cor);

  atualizarAlternador();

  const total = cartoesVisiveis();
  if (buscaTermo && total === 0) {
    quadroEl.hidden = true;
    listaEl.hidden = true;
    $("#busca-vazia-texto").textContent = 'Nenhum cartão encontrado para "' + buscaEl.value.trim() + '".';
    buscaVaziaEl.hidden = false;
    return;
  }
  buscaVaziaEl.hidden = true;
  if (modoVisao === "lista") {
    quadroEl.hidden = true;
    listaEl.hidden = false;
    renderizarLista();
  } else {
    listaEl.hidden = true;
    quadroEl.hidden = false;
    quadroEl.innerHTML = "";
    quadro.colunas.forEach((coluna, indice) => {
      const visiveis = coluna.cartoes.filter(cartaoCorresponde);
      if (buscaTermo && visiveis.length === 0) continue;
      quadroEl.appendChild(criarColunaEl(coluna, visiveis, indice));
    });
    quadroEl.appendChild(criarBotaoNovaLista());
    atualizarFadeQuadro();
    // Entrada dos cartões na abertura do quadro: leve inclinação e
    // deslize, com atraso curto por cartão (máx. 240 ms). A classe
    // sai depois para re-renderizações não repetirem a animação.
    if (proximaEntradaCartoes) {
      proximaEntradaCartoes = false;
      if (!movimentoReduzido()) {
        quadroEl.classList.add("quadro-entrando");
        const cartoes = quadroEl.querySelectorAll(".cartao");
        cartoes.forEach((el, i) => {
          // O cartão destacado (movido/concluído/selecionado) tem a
          // própria animação e não espera o atraso escalonado da entrada.
          if (el.classList.contains("recem-movido") || el.classList.contains("concluido-agora") || el.classList.contains("selecionado")) return;
          el.style.animationDelay = Math.min(i * 30, 240) + "ms";
        });
        setTimeout(() => {
          quadroEl.classList.remove("quadro-entrando");
          cartoes.forEach((el) => { el.style.animationDelay = ""; });
        }, 750);
      }
    }
  }
}

/* Indicativo de rolagem horizontal do Kanban: quando há mais colunas
   à direita, a borda direita do quadro ganha um fade (classe
   .tem-rolagem-direita); o fade some ao chegar ao fim. */
function atualizarFadeQuadro() {
  const podeRolar = quadroEl.scrollWidth > quadroEl.clientWidth + 4;
  const noFim = quadroEl.scrollLeft + quadroEl.clientWidth >= quadroEl.scrollWidth - 4;
  quadroEl.classList.toggle("tem-rolagem-direita", podeRolar && !noFim);
}

// Barrinha colorida do cabeçalho da coluna (referência Flowboard):
// cor discreta por posição da coluna, sem dado novo no banco.
const CORES_COLUNA = ["#9aa0a6", "#f59e0b", "#7c3aed", "#34a853", "#3b82f6", "#d13a24"];

function criarColunaEl(coluna, cartoes, indice = 0) {
  const col = document.createElement("section");
  col.className = "coluna";
  // Estilo de interação (reel Dgn29ftvBEE): a coluna do cartão
  // selecionado continua ativa se o quadro for re-renderizado.
  if (cartaoSelecionadoId != null && cartoes.some((k) => k.id === cartaoSelecionadoId)) col.classList.add("ativa");
  col.dataset.colunaId = coluna.id;

  const cab = document.createElement("div");
  cab.className = "coluna-cabecalho";

  const marcador = document.createElement("span");
  marcador.className = "coluna-marcador";
  marcador.setAttribute("aria-hidden", "true");
  marcador.style.background = CORES_COLUNA[indice % CORES_COLUNA.length];
  cab.appendChild(marcador);

  const titulo = document.createElement("div");
  titulo.className = "coluna-titulo";
  titulo.textContent = coluna.nome;
  titulo.title = "Clique para renomear";
  titulo.tabIndex = 0;
  titulo.setAttribute("role", "button");
  titulo.setAttribute("aria-label", "Renomear coluna " + coluna.nome);
  titulo.addEventListener("click", () => renomearColunaInline(coluna, titulo));
  titulo.addEventListener("keydown", (ev) => {
    if (ev.key === "Enter" || ev.key === " ") { ev.preventDefault(); renomearColunaInline(coluna, titulo); }
  });
  cab.appendChild(titulo);

  const cont = document.createElement("span");
  cont.className = "contador";
  cont.textContent = cartoes.length;
  cont.title = cartoes.length + (cartoes.length === 1 ? " cartão" : " cartões");
  cab.appendChild(cont);

  // "+" no cabeçalho (referências Linear/Flowboard): mesma ação do
  // botão do rodapé da coluna, sem comportamento novo.
  const addTopo = document.createElement("button");
  addTopo.type = "button";
  addTopo.className = "btn-adicionar-topo";
  addTopo.textContent = "+";
  addTopo.setAttribute("aria-label", "Adicionar cartão em " + coluna.nome);
  addTopo.addEventListener("click", () => abrirCompositorCartao(coluna, rodape, btnAdd));
  cab.appendChild(addTopo);

  const menuBtn = document.createElement("button");
  menuBtn.type = "button";
  menuBtn.className = "btn-menu";
  menuBtn.textContent = "⋯";
  menuBtn.setAttribute("aria-label", "Opções da coluna");
  menuBtn.addEventListener("click", (ev) => abrirMenuColuna(ev, coluna));
  cab.appendChild(menuBtn);

  col.appendChild(cab);

  const lista = document.createElement("div");
  lista.className = "lista-cartoes";
  lista.dataset.colunaId = coluna.id;
  lista.addEventListener("dragover", onArrastarSobre);
  lista.addEventListener("drop", onSoltar);
  lista.addEventListener("dragleave", (ev) => {
    if (listaAlvoSoltura === lista && !lista.contains(ev.relatedTarget)) limparAlvoSoltura();
  });
  if (cartoes.length === 0) {
    const vazio = document.createElement("div");
    vazio.className = "coluna-vazia";
    vazio.textContent = "Nenhum cartão aqui ainda.";
    lista.appendChild(vazio);
  }
  for (const cartao of cartoes) {
    lista.appendChild(criarCartaoEl(cartao));
  }
  col.appendChild(lista);

  const rodape = document.createElement("div");
  rodape.className = "rodape-coluna";
  const btnAdd = document.createElement("button");
  btnAdd.type = "button";
  btnAdd.className = "btn-adicionar-cartao";
  btnAdd.textContent = "+ Adicionar um cartão";
  btnAdd.addEventListener("click", () => abrirCompositorCartao(coluna, rodape, btnAdd));
  rodape.appendChild(btnAdd);
  col.appendChild(rodape);

  return col;
}

function criarCartaoEl(cartao) {
  const el = document.createElement("article");
  el.className = "cartao" + (cartao.concluido ? " concluido" : "");
  el.draggable = !buscaTermo;
  el.dataset.cartaoId = cartao.id;
  // Estilo de interação (reel Dgn29ftvBEE): o cartão selecionado
  // continua selecionado se o quadro for re-renderizado.
  if (cartaoSelecionadoId === cartao.id) el.classList.add("selecionado");

  const et = document.createElement("span");
  et.className = "etiqueta " + cartao.prioridade;
  et.textContent = PRIORIDADE_LABEL[cartao.prioridade] || cartao.prioridade;
  el.appendChild(et);
  if (cartao.sinalizado) {
    const flag = document.createElement("span");
    flag.className = "cartao-sinalizado";
    flag.textContent = "⚑ Sinalizado";
    el.appendChild(flag);
  }
  if (cartao.concluido) {
    const ok = document.createElement("span");
    ok.className = "cartao-concluido";
    ok.textContent = "✓ Concluído";
    el.appendChild(ok);
  }
  const topo = document.createElement("div");
  topo.className = "cartao-topo";
  const titulo = document.createElement("div");
  titulo.className = "cartao-titulo";
  titulo.textContent = cartao.titulo;
  topo.appendChild(titulo);
  el.appendChild(topo);

  // Redesign 2026-12-14: trecho da descrição no cartão (texto puro,
  // sem marcação Markdown), no lugar do indicador antigo de descrição.
  if (cartao.descricao) {
    const trecho = document.createElement("p");
    trecho.className = "cartao-descricao";
    trecho.textContent = cartao.descricao
      .replace(/\[([^\]]+)\]\([^)]*\)/g, "$1")
      .replace(/[#>*`_-]+/g, " ")
      .replace(/\s+/g, " ")
      .trim();
    if (trecho.textContent) el.appendChild(trecho);
  }

  const meta = document.createElement("div");
  meta.className = "cartao-meta";
  if (cartao.dataLimite) {
    const p = document.createElement("span");
    p.className = classePrazo(cartao.dataLimite);
    p.innerHTML = '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="4" width="18" height="18" rx="2"/><path d="M16 2v4"/><path d="M8 2v4"/><path d="M3 10h18"/></svg>'; p.appendChild(document.createTextNode(" " + rotuloPrazo(cartao.dataLimite)));
    meta.appendChild(p);
  }
  if (cartao.subtarefasTotal) {
    const c = document.createElement("span");
    c.className = "checklist";
    c.textContent = "✓ " + cartao.subtarefasConcluidas + "/" + cartao.subtarefasTotal + " · " + Math.round(cartao.subtarefasConcluidas / cartao.subtarefasTotal * 100) + "%";
    meta.appendChild(c);
  }
  // A linha de meta existe sempre: é onde fica o menu do cartão (⋮,
  // como na referência), à direita — mesmo sem prazo nem checklist.
  const espacador = document.createElement("span");
  espacador.className = "spacer";
  meta.appendChild(espacador);
  const menuCartao = document.createElement("button");
  menuCartao.type = "button";
  menuCartao.className = "cartao-menu";
  menuCartao.textContent = "⋮";
  menuCartao.setAttribute("aria-label", "Opções do cartão");
  menuCartao.addEventListener("click", (ev) => { ev.stopPropagation(); abrirMenuCartao(ev, cartao); });
  meta.appendChild(menuCartao);
  el.appendChild(meta);

  // Destaque breve do cartão que acabou de ser movido ou concluído (13, 19).
  if (ultimoCartaoMovido && ultimoCartaoMovido.id === cartao.id) {
    const m = ultimoCartaoMovido; ultimoCartaoMovido = null;
    aplicarDestaqueTemporario(el, m, "recem-movido");
  }
  if (ultimoCartaoConcluido && ultimoCartaoConcluido.id === cartao.id) {
    const m = ultimoCartaoConcluido; ultimoCartaoConcluido = null;
    aplicarDestaqueTemporario(el, m, "concluido-agora");
  }

  el.addEventListener("click", () => abrirModalCartao(cartao.id, el));
  // Teclado: o cartão é focável e Enter/Espaço abre o detalhe (o
  // menu ⋮ continua sendo o caminho para as demais ações).
  el.tabIndex = 0;
  el.setAttribute("role", "button");
  el.setAttribute("aria-label", "Abrir cartão: " + cartao.titulo);
  el.addEventListener("keydown", (ev) => {
    if (ev.target !== el) return;
    if (ev.key === "Enter" || ev.key === " ") { ev.preventDefault(); abrirModalCartao(cartao.id, el); }
  });
  // Resposta rápida (6) + origem do toque (2): o cartão reage no
  // instante do toque, a partir do ponto tocado — antes de qualquer
  // ida ao servidor. A pressão sai ao soltar, ao cancelar ou ao
  // começar o arraste (aí manda a classe .arrastando).
  el.addEventListener("pointerdown", (ev) => {
    if (ev.button !== 0) return;
    const r = el.getBoundingClientRect();
    if (r.width > 0 && r.height > 0) {
      el.style.transformOrigin = ((ev.clientX - r.left) / r.width * 100).toFixed(1) + "% " + ((ev.clientY - r.top) / r.height * 100).toFixed(1) + "%";
    }
    el.classList.add("pressionado");
  });
  el.addEventListener("pointerup", () => el.classList.remove("pressionado"));
  el.addEventListener("pointercancel", () => el.classList.remove("pressionado"));
  el.addEventListener("dragstart", (ev) => {
    el.classList.remove("pressionado");
    ev.dataTransfer.setData("text/plain", String(cartao.id));
    ev.dataTransfer.effectAllowed = "move";
    setTimeout(() => el.classList.add("arrastando"), 0);
  });
  el.addEventListener("dragend", () => {
    el.classList.remove("arrastando");
    el.classList.remove("pressionado");
    limparAlvoSoltura();
  });
  return el;
}

function criarBotaoNovaLista() {
  const btn = document.createElement("button");
  btn.type = "button";
  btn.className = "btn-adicionar-lista";
  btn.textContent = "+ Adicionar outra";
  btn.addEventListener("click", () => abrirCompositorLista(btn));
  return btn;
}

/* ------------------------- Visualização em lista ------------------------- */

function renderizarLista() {
  listaEl.innerHTML = "";
  for (const coluna of quadro.colunas) {
    const visiveis = coluna.cartoes.filter(cartaoCorresponde);
    if (buscaTermo && visiveis.length === 0) continue;
    const grupo = document.createElement("section");
    grupo.className = "lista-grupo";
    // Estilo de interação (reel Dgn29ftvBEE): o grupo do cartão
    // selecionado continua ativo se a lista for re-renderizada.
    if (cartaoSelecionadoId != null && visiveis.some((k) => k.id === cartaoSelecionadoId)) grupo.classList.add("ativa");
    const h = document.createElement("h3");
    h.textContent = coluna.nome + " ";
    const cont = document.createElement("span");
    cont.className = "contador";
    cont.textContent = visiveis.length;
    h.appendChild(cont);
    grupo.appendChild(h);
    if (visiveis.length === 0) {
      const vazio = document.createElement("div");
      vazio.className = "lista-vazia";
      vazio.textContent = "Nenhuma tarefa nesta lista.";
      grupo.appendChild(vazio);
    }
    for (const cartao of visiveis) {
      const linha = document.createElement("button");
      linha.type = "button";
      linha.className = "lista-linha" + (cartao.concluido ? " concluido" : "");
      linha.dataset.cartaoId = cartao.id;
      // Estilo de interação (reel Dgn29ftvBEE): a linha selecionada
      // continua selecionada se a lista for re-renderizada.
      if (cartaoSelecionadoId === cartao.id) linha.classList.add("selecionado");
      const et = document.createElement("span");
      et.className = "etiqueta " + cartao.prioridade;
      et.textContent = PRIORIDADE_LABEL[cartao.prioridade] || cartao.prioridade;
      linha.appendChild(et);
      const titulo = document.createElement("span");
      titulo.className = "titulo";
      titulo.textContent = cartao.titulo;
      linha.appendChild(titulo);
      if (cartao.sinalizado) {
        const flag = document.createElement("span");
        flag.className = "cartao-sinalizado";
        flag.textContent = "⚑";
        linha.appendChild(flag);
      }
      if (cartao.concluido) {
        const ok = document.createElement("span");
        ok.className = "cartao-concluido";
        ok.textContent = "✓";
        linha.appendChild(ok);
      }
      if (cartao.dataLimite) {
        const p = document.createElement("span");
        p.className = classePrazo(cartao.dataLimite);
        p.innerHTML = '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="4" width="18" height="18" rx="2"/><path d="M16 2v4"/><path d="M8 2v4"/><path d="M3 10h18"/></svg>'; p.appendChild(document.createTextNode(" " + rotuloPrazo(cartao.dataLimite)));
        linha.appendChild(p);
      }
      if (cartao.subtarefasTotal) {
        const c = document.createElement("span");
        c.className = "checklist";
        c.textContent = "✓ " + cartao.subtarefasConcluidas + "/" + cartao.subtarefasTotal + " · " + Math.round(cartao.subtarefasConcluidas / cartao.subtarefasTotal * 100) + "%";
        linha.appendChild(c);
      }
      linha.addEventListener("click", () => abrirModalCartao(cartao.id, linha));
      grupo.appendChild(linha);
    }
    listaEl.appendChild(grupo);
  }
}

function atualizarAlternador() {
  $("#btn-visao-kanban").classList.toggle("ativo", modoVisao === "kanban");
  $("#btn-visao-lista").classList.toggle("ativo", modoVisao === "lista");
}

function alternarVisao(modo) {
  modoVisao = modo === "lista" ? "lista" : "kanban";
  try { localStorage.setItem("fluxo-visao", modoVisao); } catch (e) { /* sem storage */ }
  atualizarAlternador();
  renderizarQuadro();
}

/* ------------------------- Notificações ------------------------- */

function chavesNotificacoesLidas() {
  try {
    const lista = JSON.parse(localStorage.getItem("fluxo-notif-lidas") || "[]");
    return new Set(Array.isArray(lista) ? lista : []);
  } catch (e) { return new Set(); }
}

function salvarNotificacoesLidas(chaves) {
  try { localStorage.setItem("fluxo-notif-lidas", JSON.stringify([...chaves])); } catch (e) { /* sem storage */ }
}

async function calcularNotificacoes() {
  const itens = [];
  for (const q of quadros) {
    let completo;
    try {
      completo = q.id === (quadro && quadro.id) && quadro ? quadro : await api("/api/quadros/" + q.id);
    } catch (e) { continue; }
    for (const coluna of completo.colunas) {
      for (const cartao of coluna.cartoes) {
        if (!cartao.dataLimite) continue;
        if (estaAtrasado(cartao.dataLimite)) {
          itens.push({
            chave: q.id + ":" + cartao.id + ":atrasado",
            tipo: "atrasado",
            quadroId: q.id, quadroNome: q.nome,
            cartaoId: cartao.id, titulo: cartao.titulo,
            dataLimite: cartao.dataLimite,
          });
        } else if (venceHoje(cartao.dataLimite)) {
          itens.push({
            chave: q.id + ":" + cartao.id + ":hoje",
            tipo: "hoje",
            quadroId: q.id, quadroNome: q.nome,
            cartaoId: cartao.id, titulo: cartao.titulo,
            dataLimite: cartao.dataLimite,
          });
        }
      }
    }
  }
  itens.sort((a, b) => {
    if (a.tipo !== b.tipo) return a.tipo === "atrasado" ? -1 : 1;
    return a.dataLimite < b.dataLimite ? -1 : 1;
  });
  return itens;
}

async function atualizarSino() {
  const bolinha = $("#bolinha-notif");
  if (quadros.length === 0) { bolinha.hidden = true; return; }
  const itens = await calcularNotificacoes();
  const lidas = chavesNotificacoesLidas();
  const naoLidas = itens.filter((i) => !lidas.has(i.chave));
  bolinha.textContent = naoLidas.length > 9 ? "9+" : String(naoLidas.length);
  bolinha.hidden = naoLidas.length === 0;
  $("#btn-notificacoes").setAttribute("aria-label", naoLidas.length === 0 ? "Notificações" : `Notificações (${naoLidas.length} não lida${naoLidas.length === 1 ? "" : "s"})`);
}

async function abrirPainelNotificacoes(ev) {
  ev.stopPropagation();
  fecharMenu();
  // currentTarget só existe durante o despacho síncrono do evento:
  // depois do primeiro await ele vira null — guardar antes.
  const botao = ev.currentTarget;
  const itens = await calcularNotificacoes();
  const lidas = chavesNotificacoesLidas();
  for (const item of itens) lidas.add(item.chave);
  salvarNotificacoesLidas(lidas);
  $("#bolinha-notif").hidden = true;

  const menu = document.createElement("div");
  menu.className = "menu";
  menu.style.minWidth = "300px";
  menu.style.maxWidth = "calc(100vw - 32px)";
  menu.style.maxHeight = "60vh";
  menu.style.overflowY = "auto";
  const rotulo = document.createElement("div");
  rotulo.className = "rotulo";
  rotulo.textContent = "Notificações";
  menu.appendChild(rotulo);
  if (itens.length === 0) {
    const vazio = document.createElement("div");
    vazio.className = "notif-vazia";
    vazio.textContent = "Nenhuma notificação. Nenhum cartão atrasado nem vencendo hoje.";
    menu.appendChild(vazio);
  }
  for (const item of itens) {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "notif";
    const tag = document.createElement("span");
    tag.className = item.tipo === "atrasado" ? "tag-atrasado" : "tag-hoje";
    tag.textContent = item.tipo === "atrasado" ? "Atrasado" : "Vence hoje";
    b.appendChild(tag);
    b.appendChild(document.createTextNode(": " + item.titulo));
    const sub = document.createElement("small");
    sub.textContent = item.quadroNome + " · " + formatarData(item.dataLimite);
    b.appendChild(sub);
    b.addEventListener("click", async () => {
      fecharMenu();
      await abrirQuadro(item.quadroId);
      await abrirModalCartao(item.cartaoId);
    });
    menu.appendChild(b);
  }
  document.body.appendChild(menu);
  const r = botao.getBoundingClientRect();
  limitarEsquerdaMenu(menu, r.right - menu.offsetWidth);
  limitarTopoMenu(menu, r);
  menuAberto = menu;
}

/* ------------------------- Compositores ------------------------- */

function abrirCompositorCartao(coluna, rodape, botao) {
  botao.hidden = true;
  const comp = document.createElement("div");
  comp.className = "compositor";
  const area = document.createElement("textarea");
  area.placeholder = "Título do cartão";
  area.setAttribute("aria-label", "Título do cartão");
  const acoes = document.createElement("div");
  acoes.className = "compositor-acoes";
  const btnAdd = document.createElement("button");
  btnAdd.type = "button";
  btnAdd.className = "btn btn-primario";
  btnAdd.textContent = "Adicionar cartão";
  const btnX = document.createElement("button");
  btnX.type = "button";
  btnX.className = "btn-fechar";
  btnX.textContent = "×";
  btnX.setAttribute("aria-label", "Fechar");
  const fechar = () => { comp.remove(); botao.hidden = false; };
  btnX.addEventListener("click", fechar);
  const enviar = async () => {
    const titulo = area.value.trim();
    if (!titulo) { area.focus(); return; }
    btnAdd.disabled = true;
    try {
      await api("/api/colunas/" + coluna.id + "/cartoes", "POST", { titulo });
      toast("Cartão criado com sucesso!");
      await abrirQuadro(quadro.id);
      atualizarSino();
    } catch (e) { erroApi(e); btnAdd.disabled = false; }
  };
  btnAdd.addEventListener("click", enviar);
  area.addEventListener("keydown", (ev) => {
    if (ev.key === "Enter" && !ev.shiftKey) { ev.preventDefault(); enviar(); }
    if (ev.key === "Escape") fechar();
  });
  acoes.appendChild(btnAdd);
  acoes.appendChild(btnX);
  comp.appendChild(area);
  comp.appendChild(acoes);
  rodape.appendChild(comp);
  area.focus();
}

function abrirCompositorLista(botao) {
  const box = document.createElement("div");
  box.className = "nova-lista";
  const input = document.createElement("input");
  input.type = "text";
  input.maxLength = 100;
  input.placeholder = "Nome da lista";
  input.setAttribute("aria-label", "Nome da lista");
  const acoes = document.createElement("div");
  acoes.className = "compositor-acoes";
  const btnAdd = document.createElement("button");
  btnAdd.type = "button";
  btnAdd.className = "btn btn-primario";
  btnAdd.textContent = "Adicionar lista";
  const btnX = document.createElement("button");
  btnX.type = "button";
  btnX.className = "btn-fechar";
  btnX.textContent = "×";
  const fechar = () => box.replaceWith(botao);
  btnX.addEventListener("click", fechar);
  const enviar = async () => {
    const nome = input.value.trim();
    if (!nome) { input.focus(); return; }
    btnAdd.disabled = true;
    try {
      await api("/api/quadros/" + quadro.id + "/colunas", "POST", { nome });
      toast("Lista criada.");
      await abrirQuadro(quadro.id);
    } catch (e) { erroApi(e); btnAdd.disabled = false; }
  };
  btnAdd.addEventListener("click", enviar);
  input.addEventListener("keydown", (ev) => {
    if (ev.key === "Enter") enviar();
    if (ev.key === "Escape") fechar();
  });
  acoes.appendChild(btnAdd);
  acoes.appendChild(btnX);
  box.appendChild(input);
  box.appendChild(acoes);
  botao.replaceWith(box);
  input.focus();
}

/* ------------------------- Menus ------------------------- */

let menuAberto = null;
function fecharMenu() { if (menuAberto) { menuAberto.remove(); menuAberto = null; } }

/* O menu abre abaixo do botão que o chamou, mas nunca sai por baixo
   da tela: perto do rodapé ele sobe o quanto for preciso (antes o
   `top` era sempre `r.bottom + 6`, sem clamp vertical). */
function limitarTopoMenu(menu, r) {
  const altura = menu.offsetHeight || 0;
  menu.style.top = Math.max(8, Math.min(r.bottom + 6, window.innerHeight - altura - 8)) + "px";
}

/* Idem na horizontal: o clamp usa a largura real do menu (antes cada
   menu assumia 200/220px e, no celular, menu mais largo que isso
   saía pela direita). No desktop o resultado é o mesmo de antes. */
function limitarEsquerdaMenu(menu, desejado) {
  const largura = menu.offsetWidth || 0;
  menu.style.left = Math.max(8, Math.min(desejado, window.innerWidth - largura - 8)) + "px";
}

function abrirMenuColuna(ev, coluna) {
  ev.stopPropagation();
  fecharMenu();
  const menu = document.createElement("div");
  menu.className = "menu";
  const idx = quadro.colunas.findIndex((c) => c.id === coluna.id);

  const renomear = document.createElement("button");
  renomear.type = "button";
  renomear.textContent = "Renomear lista";
  renomear.addEventListener("click", () => {
    fecharMenu();
    const tituloEl = document.querySelector('.coluna[data-coluna-id="' + coluna.id + '"] .coluna-titulo');
    if (tituloEl) renomearColunaInline(coluna, tituloEl);
  });
  menu.appendChild(renomear);

  const esquerda = document.createElement("button");
  esquerda.type = "button";
  esquerda.textContent = "← Mover para a esquerda";
  esquerda.disabled = idx <= 0;
  esquerda.addEventListener("click", async () => {
    fecharMenu();
    await moverColuna(coluna, idx - 1);
  });
  menu.appendChild(esquerda);

  const direita = document.createElement("button");
  direita.type = "button";
  direita.textContent = "Mover para a direita →";
  direita.disabled = idx < 0 || idx >= quadro.colunas.length - 1;
  direita.addEventListener("click", async () => {
    fecharMenu();
    await moverColuna(coluna, idx + 1);
  });
  menu.appendChild(direita);

  const excluir = document.createElement("button");
  excluir.type = "button";
  excluir.className = "perigo";
  excluir.textContent = "Excluir lista";
  excluir.addEventListener("click", async () => {
    fecharMenu();
    if (!confirm('Excluir a lista "' + coluna.nome + '" e todos os cartões dela?')) return;
    try {
      await api("/api/colunas/" + coluna.id, "DELETE");
      toast("Lista excluída.");
      await abrirQuadro(quadro.id);
    } catch (e) { erroApi(e); }
  });
  menu.appendChild(excluir);

  document.body.appendChild(menu);
  const r = ev.currentTarget.getBoundingClientRect();
  limitarEsquerdaMenu(menu, r.left);
  limitarTopoMenu(menu, r);
  menuAberto = menu;
}

/* ------------------------- Menu do cartão (Kan Do) -------------------------
   Menu completo: sinalizar, concluir, arquivar, copiar link e
   prioridade — tudo chama a API de verdade (PUT /api/cartoes/{id}/estado
   ou PUT /api/cartoes/{id}); nada aqui é decorativo. Na demonstração
   o mesmo caminho passa pelo apiLocal, sem nenhuma chamada /api/*. */

async function alterarEstadoCartao(cartao, patch, msg) {
  try {
    await api("/api/cartoes/" + cartao.id + "/estado", "PUT", patch);
    toast(msg);
    // Tempo certo (14): concluir é a ação rara e mais marcada — o
    // cartão ganha um destaque breve ao reaparecer (ver criarCartaoEl).
    if (patch.concluido === true) ultimoCartaoConcluido = { id: cartao.id, ate: Date.now() + 5000 };
    if (quadro) await abrirQuadro(quadro.id);
    atualizarSino();
  } catch (e) { erroApi(e); }
}

async function copiarLinkCartao(cartao) {
  if (!quadro) return;
  const link = location.origin + location.pathname + "?quadro=" + quadro.id + "&cartao=" + cartao.id;
  try {
    await navigator.clipboard.writeText(link);
    toast("Link do cartão copiado.");
  } catch (e) {
    // Sem clipboard API (ex.: contexto sem HTTPS): mostra o link para
    // copiar manualmente.
    window.prompt("Copie o link do cartão:", link);
  }
}

function abrirMenuCartao(ev, cartao) {
  ev.stopPropagation();
  fecharMenu();
  const menu = document.createElement("div");
  menu.className = "menu";

  const item = (texto, aoClicar, classe) => {
    const b = document.createElement("button");
    b.type = "button";
    b.textContent = texto;
    if (classe) b.className = classe;
    b.addEventListener("click", () => { fecharMenu(); aoClicar(); });
    menu.appendChild(b);
    return b;
  };

  item("Abrir detalhes", () => abrirModalCartao(cartao.id));
  item(cartao.sinalizado ? "✓ Sinalizado — remover sinalização" : "⚑ Sinalizar cartão",
    () => alterarEstadoCartao(cartao, { sinalizado: !cartao.sinalizado }, cartao.sinalizado ? "Sinalização removida." : "Cartão sinalizado."));
  item(cartao.concluido ? "✓ Concluído — desmarcar" : "✓ Marcar como concluído",
    () => alterarEstadoCartao(cartao, { concluido: !cartao.concluido }, cartao.concluido ? "Cartão desmarcado como concluído." : "Cartão marcado como concluído."));
  item("Copiar link", () => copiarLinkCartao(cartao));

  const rotulo = document.createElement("div");
  rotulo.className = "rotulo";
  rotulo.textContent = "Prioridade";
  menu.appendChild(rotulo);
  for (const p of ["alta", "media", "baixa"]) {
    item((cartao.prioridade === p ? "✓ " : "") + PRIORIDADE_LABEL[p], async () => {
      try {
        await api("/api/cartoes/" + cartao.id, "PUT", { prioridade: p });
        toast("Prioridade alterada para " + PRIORIDADE_LABEL[p].toLowerCase() + ".");
        if (quadro) await abrirQuadro(quadro.id);
      } catch (e) { erroApi(e); }
    });
  }

  item("Arquivar cartão", () => alterarEstadoCartao(cartao, { arquivado: true }, "Cartão arquivado. Veja em Mais → Cartões arquivados."));
  item("Excluir cartão", async () => {
    if (!confirm('Excluir o cartão "' + cartao.titulo + '"?')) return;
    try {
      await api("/api/cartoes/" + cartao.id, "DELETE");
      toast("Cartão excluído.");
      await abrirQuadro(quadro.id);
      atualizarSino();
    } catch (e) { erroApi(e); }
  }, "perigo");

  document.body.appendChild(menu);
  const r = ev.currentTarget.getBoundingClientRect();
  limitarEsquerdaMenu(menu, r.right - menu.offsetWidth);
  limitarTopoMenu(menu, r);
  menuAberto = menu;
}

/* Menu do perfil (chevron na sidebar, como na referência): mostra o
   e-mail da sessão e o Sair. Não há botão de Sair solto na sidebar. */
function abrirMenuPerfil(ev) {
  ev.stopPropagation();
  fecharMenu();
  const menu = document.createElement("div");
  menu.className = "menu";

  if (usuarioAtual && usuarioAtual.email) {
    const rotulo = document.createElement("div");
    rotulo.className = "rotulo";
    rotulo.textContent = usuarioAtual.email;
    menu.appendChild(rotulo);
  }

  const sairBtn = document.createElement("button");
  sairBtn.type = "button";
  sairBtn.id = "btn-sair";
  sairBtn.textContent = "Sair";
  sairBtn.addEventListener("click", async () => { fecharMenu(); await sair(); });
  menu.appendChild(sairBtn);

  document.body.appendChild(menu);
  const r = ev.currentTarget.getBoundingClientRect();
  limitarEsquerdaMenu(menu, r.left);
  menu.style.bottom = (window.innerHeight - r.top + 8) + "px";
  menuAberto = menu;
}

function abrirMenuMais(ev) {
  ev.stopPropagation();
  fecharMenu();
  if (!quadro) return;
  const menu = document.createElement("div");
  menu.className = "menu";

  const novo = document.createElement("button");
  novo.type = "button";
  novo.textContent = "Novo quadro";
  novo.addEventListener("click", () => { fecharMenu(); abrirModalNovoQuadro($("#btn-mais")); });
  menu.appendChild(novo);

  const renomear = document.createElement("button");
  renomear.type = "button";
  renomear.textContent = "Renomear quadro";
  renomear.addEventListener("click", () => { fecharMenu(); renomearQuadroInline(); });
  menu.appendChild(renomear);

  const arquivar = document.createElement("button");
  arquivar.type = "button";
  arquivar.textContent = "Arquivar quadro";
  arquivar.addEventListener("click", async () => { fecharMenu(); await arquivarQuadroAtual(); });
  menu.appendChild(arquivar);

  const duplicar = document.createElement("button");
  duplicar.type = "button";
  duplicar.textContent = "Duplicar quadro";
  duplicar.addEventListener("click", async () => { fecharMenu(); await duplicarQuadroAtual(); });
  menu.appendChild(duplicar);

  const arquivados = document.createElement("button");
  arquivados.type = "button";
  arquivados.textContent = "Cartões arquivados";
  arquivados.addEventListener("click", async () => { fecharMenu(); await abrirModalCartoesArquivados($("#btn-mais")); });
  menu.appendChild(arquivados);

  const excluir = document.createElement("button");
  excluir.type = "button";
  excluir.id = "btn-excluir-quadro";
  excluir.className = "perigo";
  excluir.textContent = "Excluir quadro";
  excluir.addEventListener("click", async () => {
    fecharMenu();
    if (!confirm('Excluir o quadro "' + quadro.nome + '" com todas as listas e cartões?')) return;
    try {
      await api("/api/quadros/" + quadro.id, "DELETE");
      toast("Quadro excluído.");
      localStorage.removeItem("fluxo-quadro-atual");
      await carregarQuadros();
    } catch (e) { erroApi(e); }
  });
  menu.appendChild(excluir);

  document.body.appendChild(menu);
  const r = ev.currentTarget.getBoundingClientRect();
  limitarEsquerdaMenu(menu, r.right - menu.offsetWidth);
  limitarTopoMenu(menu, r);
  menuAberto = menu;
}

/* ------------------------- Cartões arquivados -------------------------
   Modal com os cartões arquivados do quadro aberto (GET
   /api/quadros/{id}/cartoes-arquivados, migração v8): restaurar volta
   o cartão ao quadro (PUT /estado {arquivado:false}); excluir apaga
   de vez. Na demonstração passa pelo apiLocal, sem chamada /api/*. */

async function abrirModalCartoesArquivados(retornoFoco) {
  if (!quadro) return;
  // O abridor é capturado antes da busca assíncrona: depois dela o
  // elemento focado já pode ser outro (o item do menu some ao fechar).
  const retornoCapturado = retornoFoco && retornoFoco.nodeType === 1
    ? retornoFoco : document.activeElement;
  const fundo = $("#modal-cartoes-arquivados");
  registrarAberturaModal(fundo, retornoCapturado);
  fundo.classList.add("aberto");
  await renderizarCartoesArquivados();
  focarPrimeiroModalSeFocoFora(fundo);
}

function fecharModalCartoesArquivados(restaurarFoco = true) {
  const fundo = $("#modal-cartoes-arquivados");
  const estavaAberto = fundo.classList.contains("aberto");
  fundo.classList.remove("aberto");
  if (estavaAberto) {
    if (restaurarFoco) registrarFechamentoModal(fundo);
    else removerRegistroModal(fundo);
  }
}

async function renderizarCartoesArquivados() {
  const el = $("#lista-cartoes-arquivados");
  el.innerHTML = "";
  let lista;
  try {
    lista = await api("/api/quadros/" + quadro.id + "/cartoes-arquivados");
  } catch (e) { erroApi(e); return; }
  if (lista.length === 0) {
    const vazio = document.createElement("p");
    vazio.className = "detalhe-vazio";
    vazio.textContent = "Nenhum cartão arquivado neste quadro.";
    el.appendChild(vazio);
    // Restaurar/excluir o último cartão remove o botão focado: o
    // foco pousa no Fechar em vez de se perder no body.
    focarPrimeiroModalSeFocoFora($("#modal-cartoes-arquivados"));
    return;
  }
  for (const cartao of lista) {
    const linha = document.createElement("div");
    linha.className = "arquivado-cartao-linha";
    const et = document.createElement("span");
    et.className = "etiqueta " + cartao.prioridade;
    et.textContent = PRIORIDADE_LABEL[cartao.prioridade] || cartao.prioridade;
    linha.appendChild(et);
    const nome = document.createElement("span");
    nome.className = "nome";
    nome.textContent = cartao.titulo;
    linha.appendChild(nome);
    const btnRestaurar = document.createElement("button");
    btnRestaurar.type = "button";
    btnRestaurar.className = "btn btn-neutro";
    btnRestaurar.textContent = "Restaurar";
    btnRestaurar.addEventListener("click", async () => {
      try {
        await api("/api/cartoes/" + cartao.id + "/estado", "PUT", { arquivado: false });
        toast("Cartão restaurado.");
        await renderizarCartoesArquivados();
        await abrirQuadro(quadro.id);
      } catch (e) { erroApi(e); }
    });
    linha.appendChild(btnRestaurar);
    const btnExcluir = document.createElement("button");
    btnExcluir.type = "button";
    btnExcluir.className = "btn btn-perigo";
    btnExcluir.textContent = "Excluir";
    btnExcluir.addEventListener("click", async () => {
      if (!confirm('Excluir definitivamente o cartão "' + cartao.titulo + '"?')) return;
      try {
        await api("/api/cartoes/" + cartao.id, "DELETE");
        toast("Cartão excluído definitivamente.");
        await renderizarCartoesArquivados();
        await abrirQuadro(quadro.id);
      } catch (e) { erroApi(e); }
    });
    linha.appendChild(btnExcluir);
    el.appendChild(linha);
  }
  // Depois de restaurar/excluir, a lista é redesenhada e o botão
  // focado some: devolve o foco para dentro do modal.
  focarPrimeiroModalSeFocoFora($("#modal-cartoes-arquivados"));
}

document.addEventListener("click", (ev) => {
  if (menuAberto && !menuAberto.contains(ev.target)) fecharMenu();
  const res = $("#resultados-busca");
  if (res && !res.hidden && !ev.target.closest(".busca")) res.hidden = true;
});

async function moverColuna(coluna, novaPosicao) {
  try {
    await api("/api/colunas/" + coluna.id, "PUT", { posicao: novaPosicao });
    await abrirQuadro(quadro.id);
  } catch (e) { erroApi(e); }
}

/* ------------------------- Renomear ------------------------- */

function renomearColunaInline(coluna, tituloEl) {
  const input = document.createElement("input");
  input.type = "text";
  input.maxLength = 100;
  input.value = coluna.nome;
  tituloEl.textContent = "";
  tituloEl.appendChild(input);
  input.focus();
  input.select();
  let salvo = false;
  const salvar = async () => {
    if (salvo) return;
    salvo = true;
    const nome = input.value.trim();
    if (nome && nome !== coluna.nome) {
      try {
        await api("/api/colunas/" + coluna.id, "PUT", { nome });
        await abrirQuadro(quadro.id);
        return;
      } catch (e) { erroApi(e); }
    }
    await abrirQuadro(quadro.id);
  };
  input.addEventListener("keydown", (ev) => {
    if (ev.key === "Enter") salvar();
    if (ev.key === "Escape") { salvo = true; abrirQuadro(quadro.id); }
  });
  input.addEventListener("blur", salvar);
}

function renomearQuadroInline() {
  if (!quadro) return;
  const area = $("#area-nome-quadro");
  const input = document.createElement("input");
  input.type = "text";
  input.maxLength = 100;
  input.value = quadro.nome;
  input.setAttribute("aria-label", "Novo nome do quadro");
  area.innerHTML = "";
  area.appendChild(input);
  input.focus();
  input.select();
  let salvo = false;
  const salvar = async () => {
    if (salvo) return;
    salvo = true;
    const nome = input.value.trim();
    if (nome && nome !== quadro.nome) {
      try {
        await api("/api/quadros/" + quadro.id, "PUT", { nome });
        await carregarQuadros();
        toast("Quadro renomeado.");
        return;
      } catch (e) { erroApi(e); }
    }
    renderizarQuadro();
  };
  input.addEventListener("keydown", (ev) => {
    if (ev.key === "Enter") salvar();
    if (ev.key === "Escape") { salvo = true; renderizarQuadro(); }
  });
  input.addEventListener("blur", salvar);
}

/* ------------- Animações dos 19 princípios (reel Dgs9COZN0wo) -------------
   Autor do reel: @ericsampx — SÓ os princípios, NADA do visual dele.
   Tudo leve e contido: sem bounce, sem pop. As animações via JS
   (FLIP do modal e deslize dos vizinhos) são guardadas por
   movimentoReduzido(); as de CSS são desligadas pelo bloco de
   movimento reduzido do fluxo.css. */

/* FLIP (continuidade, 11): anima o modal do cartão a partir do cartão
   no quadro — e de volta para ele ao fechar. Funções puras e testáveis:
   dados os retângulos de origem e destino, devolvem o deslocamento e
   a escala do primeiro quadro da animação (medidos a partir do centro,
   porque a origem do transform é o centro do elemento). */
function calcularFlip(origem, destino) {
  if (!origem || !destino || !origem.width || !origem.height || !destino.width || !destino.height) return null;
  const cxOrigem = origem.left + origem.width / 2;
  const cyOrigem = origem.top + origem.height / 2;
  const cxDestino = destino.left + destino.width / 2;
  const cyDestino = destino.top + destino.height / 2;
  return {
    dx: cxOrigem - cxDestino,
    dy: cyOrigem - cyDestino,
    sx: origem.width / destino.width,
    sy: origem.height / destino.height,
  };
}
function transformacaoFlip(flip) {
  if (!flip) return "";
  return "translate(" + flip.dx + "px, " + flip.dy + "px) scale(" + flip.sx + ", " + flip.sy + ")";
}

/* Estado da animação do modal do cartão (pode ser interrompida, 15):
   abrir ou fechar de novo cancela a animação em curso. O pedido de
   recarregar o quadro fica guardado e nunca se perde: fechar duas
   vezes seguidas (ou abrir outro cartão no meio do fechamento)
   recarrega uma só vez. */
let animacaoModalCartao = null; // Animation (WAAPI) em curso, ou null
let timerFecharModalCartao = 0; // fallback que fecha o modal se a animação falhar
let tokenFechamentoModal = 0; // invalida fechamentos antigos
let recarregarQuadroAposModal = false; // o quadro precisa recarregar ao fechar

function concluirFechamentoModal() {
  if (!recarregarQuadroAposModal || !quadro) {
    recarregarQuadroAposModal = false;
    return Promise.resolve();
  }
  recarregarQuadroAposModal = false;
  // Devolve a promessa da recarga: quem fecha o modal espera o quadro
  // redesenhado para devolver o foco ao cartão (o elemento antigo é
  // substituído na recarga).
  return abrirQuadro(quadro.id).then(() => atualizarSino()).catch(() => {});
}

function cancelarAnimacaoModalCartao() {
  if (animacaoModalCartao) { animacaoModalCartao.cancel(); animacaoModalCartao = null; }
  if (timerFecharModalCartao) { clearTimeout(timerFecharModalCartao); timerFecharModalCartao = 0; }
  tokenFechamentoModal++;
  concluirFechamentoModal();
}

/* Destaque do diferente (13) + pico e fim (19): o cartão que acabou
   de ser movido ou marcado como concluído ganha um destaque breve ao
   reaparecer no quadro. Vale por 5 s: se o cartão estiver filtrado na
   hora, o destaque aparece quando ele voltar a ser visível. */
let ultimoCartaoMovido = null; // {id, ate}
let ultimoCartaoConcluido = null; // {id, ate}
function aplicarDestaqueTemporario(el, marcador, classe) {
  if (!marcador || Date.now() >= marcador.ate || movimentoReduzido()) return;
  el.classList.add(classe);
  el.addEventListener("animationend", () => el.classList.remove(classe), { once: true });
  setTimeout(() => el.classList.remove(classe), 700);
}

/* Ação secundária (16) + animação que dá para interromper (15): quando
   o espaço fantasma muda de lugar, os cartões vizinhos deslizam para
   o lugar novo em vez de saltar. Só anima quem mudou de posição; uma
   animação anterior do mesmo cartão é cancelada antes de outra começar. */
const animacoesIrmaos = new Map(); // elemento -> Animation
function animarDeslocamentoIrmaos(antes) {
  for (const [el, topoAntes] of antes) {
    if (!el.isConnected) continue;
    const dy = topoAntes - el.getBoundingClientRect().top;
    if (Math.abs(dy) < 1) continue;
    const anterior = animacoesIrmaos.get(el);
    if (anterior) anterior.cancel();
    const anim = el.animate(
      [{ transform: "translateY(" + dy + "px)" }, { transform: "translateY(0)" }],
      { duration: 180, easing: "cubic-bezier(.4, 0, .2, 1)" }
    );
    animacoesIrmaos.set(el, anim);
    anim.onfinish = () => { if (animacoesIrmaos.get(el) === anim) animacoesIrmaos.delete(el); };
    anim.oncancel = () => { if (animacoesIrmaos.get(el) === anim) animacoesIrmaos.delete(el); };
  }
}

/* Destaque do diferente (13) + Lei de Fitts (8): a coluna inteira é o
   alvo da soltura e fica visível enquanto o cartão passa sobre ela. */
let listaAlvoSoltura = null;
function marcarAlvoSoltura(lista) {
  if (listaAlvoSoltura === lista) return;
  if (listaAlvoSoltura) listaAlvoSoltura.classList.remove("alvo-soltura");
  listaAlvoSoltura = lista;
  lista.classList.add("alvo-soltura");
}
function limparAlvoSoltura() {
  if (listaAlvoSoltura) listaAlvoSoltura.classList.remove("alvo-soltura");
  listaAlvoSoltura = null;
}

/* Estilo de interação (reel Dgn29ftvBEE, @rafanagatani): o cartão cujo
   detalhe está aberto fica selecionado (inversão) e a coluna dele
   fica ativa. O id fica guardado para a seleção sobreviver a
   re-renderizações: criarCartaoEl/criarColunaEl/renderizarLista
   reaplicam as classes ao recriar os elementos. */
let cartaoSelecionadoId = null;
function marcarSelecaoCartao(id, origemEl) {
  limparSelecaoCartao();
  if (id == null) return;
  cartaoSelecionadoId = id;
  const el = (origemEl && origemEl.isConnected) ? origemEl : document.querySelector('[data-cartao-id="' + id + '"]');
  if (!el) return;
  el.classList.add("selecionado");
  const coluna = el.closest(".coluna");
  if (coluna) coluna.classList.add("ativa");
  const grupo = el.closest(".lista-grupo");
  if (grupo) grupo.classList.add("ativa");
}
function limparSelecaoCartao() {
  cartaoSelecionadoId = null;
  document.querySelectorAll(".cartao.selecionado, .lista-linha.selecionado").forEach((el) => el.classList.remove("selecionado"));
  document.querySelectorAll(".coluna.ativa, .lista-grupo.ativa").forEach((el) => el.classList.remove("ativa"));
}

/* ------------------------- Arrastar e soltar ------------------------- */

let placeholder = null;

function onArrastarSobre(ev) {
  ev.preventDefault();
  ev.dataTransfer.dropEffect = "move";
  const lista = ev.currentTarget;
  if (!placeholder) {
    placeholder = document.createElement("div");
    placeholder.className = "placeholder";
  }
  const depois = elementoApos(lista, ev.clientY);
  // Se o placeholder já está no lugar certo, nada muda: o dragover
  // dispara sem parar enquanto o mouse fica parado.
  const jaPosicionado = placeholder.parentNode === lista &&
    (depois ? placeholder.nextElementSibling === depois : !placeholder.nextElementSibling);
  if (jaPosicionado) { marcarAlvoSoltura(lista); return; }
  // Ação secundária (16): captura onde os vizinhos estão antes de mover
  // o placeholder, para deslizarem até o lugar novo em vez de saltar.
  let antes = null;
  if (!movimentoReduzido()) {
    antes = new Map();
    const listas = [lista];
    if (placeholder.parentNode && placeholder.parentNode.classList &&
        placeholder.parentNode.classList.contains("lista-cartoes")) listas.push(placeholder.parentNode);
    for (const l of listas) {
      for (const el of l.querySelectorAll(".cartao:not(.arrastando)")) {
        antes.set(el, el.getBoundingClientRect().top);
      }
    }
  }
  if (depois) lista.insertBefore(placeholder, depois);
  else lista.appendChild(placeholder);
  if (antes && antes.size) animarDeslocamentoIrmaos(antes);
  marcarAlvoSoltura(lista);
}

function elementoApos(lista, y) {
  const cartoes = [...lista.querySelectorAll(".cartao:not(.arrastando)")];
  for (const el of cartoes) {
    const r = el.getBoundingClientRect();
    if (y < r.top + r.height / 2) return el;
  }
  return null;
}

async function onSoltar(ev) {
  ev.preventDefault();
  const lista = ev.currentTarget;
  const cartaoId = ev.dataTransfer.getData("text/plain");
  if (!cartaoId || !placeholder) return;
  const colunaId = Number(lista.dataset.colunaId);
  const irmaos = [...lista.querySelectorAll(".cartao:not(.arrastando)")];
  let posicao = irmaos.length;
  const idxPlaceholder = [...lista.children].indexOf(placeholder);
  if (idxPlaceholder >= 0) {
    posicao = [...lista.children].slice(0, idxPlaceholder).filter((n) => n.classList.contains("cartao")).length;
  }
  placeholder.remove();
  placeholder = null;
  limparAlvoSoltura();
  try {
    await api("/api/cartoes/" + cartaoId + "/mover", "PUT", { colunaId, posicao });
    // Pico e fim (19): o cartão solto ganha um destaque breve ao reaparecer.
    ultimoCartaoMovido = { id: Number(cartaoId), ate: Date.now() + 5000 };
    await abrirQuadro(quadro.id);
  } catch (e) { erroApi(e); await abrirQuadro(quadro.id); }
}

/* ------------------------- Markdown da descrição -------------------------
   Subconjunto seguro, sem biblioteca externa: o texto é escapado
   primeiro e só depois vira HTML — nenhuma tag digitada pelo usuário
   chega ao DOM como HTML. Suporta títulos (#, ##, ###), **negrito**,
   *itálico*, `código`, links [texto](url) e listas com - ou *. */

function escaparHtml(s) {
  return s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");
}

function markdownInline(texto) {
  let html = escaparHtml(texto);
  html = html.replace(/`([^`\n]+)`/g, "<code>$1</code>");
  html = html.replace(/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g, '<a href="$2" target="_blank" rel="noopener">$1</a>');
  html = html.replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>");
  html = html.replace(/(^|[^*])\*([^*\n]+)\*/g, "$1<em>$2</em>");
  return html;
}

function renderizarMarkdown(texto) {
  const linhas = (texto || "").replace(/\r\n/g, "\n").split("\n");
  let html = "";
  let listaAberta = false;
  const fecharLista = () => { if (listaAberta) { html += "</ul>"; listaAberta = false; } };
  for (const linha of linhas) {
    const item = linha.match(/^[-*]\s+(.+)$/);
    if (item) {
      if (!listaAberta) { html += "<ul>"; listaAberta = true; }
      html += "<li>" + markdownInline(item[1]) + "</li>";
      continue;
    }
    fecharLista();
    const titulo = linha.match(/^(#{1,3})\s+(.+)$/);
    if (titulo) {
      const nivel = titulo[1].length;
      html += "<h" + nivel + ">" + markdownInline(titulo[2]) + "</h" + nivel + ">";
      continue;
    }
    if (linha.trim() === "") continue;
    html += "<p>" + markdownInline(linha) + "</p>";
  }
  fecharLista();
  return html || "<p class=\"descricao-vazia\">Sem descrição.</p>";
}

let descricaoPrevia = false; // modal do cartão: editando ou visualizando

function alternarPreviaDescricao() {
  if (!cartaoAberto) return;
  descricaoPrevia = !descricaoPrevia;
  const campo = $("#campo-descricao");
  const previa = $("#descricao-preview");
  const btn = $("#btn-alternar-descricao");
  if (descricaoPrevia) {
    previa.innerHTML = renderizarMarkdown(campo.value);
    campo.hidden = true;
    previa.hidden = false;
    btn.textContent = "Editar descrição";
  } else {
    campo.hidden = false;
    previa.hidden = true;
    btn.textContent = "Visualizar descrição";
  }
}

/* ------------------------- Modal do cartão ------------------------- */

async function abrirModalCartao(cartaoId, origemEl) {
  // Continuidade (11): guarda de onde o modal vai crescer — o cartão
  // (ou a linha, na visão em lista). A posição é conferida de novo
  // depois da busca, caso o quadro tenha mudado no meio do caminho.
  const origemCapturada = origemEl || document.querySelector('[data-cartao-id="' + cartaoId + '"]');
  const rectCapturado = origemCapturada ? origemCapturada.getBoundingClientRect() : null;
  // Abridor para a devolução do foco ao fechar: o próprio cartão (ou
  // a linha); sem ele, o elemento focado no momento do pedido.
  const retornoCapturado = origemCapturada || document.activeElement;
  try {
    const cartao = await api("/api/cartoes/" + cartaoId);
    cartaoAberto = cartao;
    $("#modal-cartao-titulo").textContent = "Editar cartão";
    $("#campo-titulo").value = cartao.titulo;
    $("#campo-descricao").value = cartao.descricao || "";
    // A prévia Markdown sempre volta para o modo de edição ao abrir.
    descricaoPrevia = false;
    $("#campo-descricao").hidden = false;
    $("#descricao-preview").hidden = true;
    $("#descricao-preview").innerHTML = "";
    $("#btn-alternar-descricao").textContent = "Visualizar descrição";
    $("#campo-prioridade").value = cartao.prioridade;
    $("#campo-prazo").value = cartao.dataLimite || "";
    const sel = $("#campo-coluna");
    sel.innerHTML = "";
    for (const coluna of quadro.colunas) {
      const opt = document.createElement("option");
      opt.value = coluna.id;
      opt.textContent = coluna.nome;
      sel.appendChild(opt);
    }
    const colunaAtual = quadro.colunas.find((c) => c.cartoes.some((k) => k.id === cartao.id));
    if (colunaAtual) sel.value = String(colunaAtual.id);
    detalheMudou = false;
    $("#campo-nova-subtarefa").value = "";
    $("#campo-novo-comentario").value = "";
    $("#campo-anexo").value = "";
    // A barra de progresso começa vazia a cada abertura do detalhe
    // e se preenche de forma gradual (ver renderizarSubtarefas).
    $("#barra-progresso-subtarefas").hidden = true;
    $("#preenchimento-subtarefas").style.width = "0";
    renderizarDetalheCartao();
    cancelarAnimacaoModalCartao();
    registrarAberturaModal($("#modal-cartao"), retornoCapturado);
    $("#modal-cartao").classList.remove("fechando");
    $("#modal-cartao").classList.add("aberto");
    // O modal cresce a partir do cartão (FLIP); sem origem, ou com
    // movimento reduzido, abre com o fade suave do CSS.
    if (!movimentoReduzido() && rectCapturado) {
      const modalEl = document.querySelector("#modal-cartao .modal");
      const elAtual = document.querySelector('[data-cartao-id="' + cartaoId + '"]');
      const origemRect = elAtual ? elAtual.getBoundingClientRect() : rectCapturado;
      if (modalEl) {
        const flip = calcularFlip(origemRect, modalEl.getBoundingClientRect());
        if (flip) {
          animacaoModalCartao = modalEl.animate(
            [{ transform: transformacaoFlip(flip), opacity: 0.4 }, { transform: "none", opacity: 1 }],
            { duration: 220, easing: "cubic-bezier(.4, 0, .2, 1)" }
          );
          animacaoModalCartao.onfinish = () => { animacaoModalCartao = null; };
          animacaoModalCartao.oncancel = () => { animacaoModalCartao = null; };
        }
      }
    }
    $("#campo-titulo").focus();
    // Estilo de interação (reel Dgn29ftvBEE): marca o cartão e a
    // coluna dele como selecionados enquanto o detalhe está aberto.
    marcarSelecaoCartao(cartaoId, origemCapturada);
  } catch (e) { erroApi(e); }
}

function fecharModalCartao(recarregar = false) {
  // Estilo de interação (reel Dgn29ftvBEE): a seleção fecha junto
  // com o modal, nos dois caminhos de fechamento (com e sem FLIP).
  limparSelecaoCartao();
  const fundo = $("#modal-cartao");
  // Subtarefas, comentários ou anexos mudaram (ou o cartão foi
  // salvo): o quadro atrás do modal precisa recarregar para
  // mostrar o progresso e o selo de prazo atualizados. O pedido
  // fica guardado e não se perde se o fechamento for interrompido.
  recarregarQuadroAposModal = recarregarQuadroAposModal || detalheMudou || recarregar === true;
  const cartaoId = cartaoAberto ? cartaoAberto.id : null;
  cartaoAberto = null;
  detalheMudou = false;
  // Entrada de foco desta abertura: se outro cartão abrir durante a
  // animação/recarga, a entrada muda e este fechamento não devolve
  // foco por cima do modal novo.
  const entradaFoco = pilhaFocoModais.find((e) => e.fundo === fundo) || null;
  const concluir = () => {
    // Espera a recarga do quadro (quando há) para o foco pousar no
    // cartão já redesenhado; sem recarga, resolve no próximo tick.
    Promise.resolve(concluirFechamentoModal()).finally(() => {
      registrarFechamentoModal(fundo, entradaFoco, { somenteSeFocoPerdido: true });
    });
  };
  if (!fundo || !fundo.classList.contains("aberto")) {
    if (fundo) fundo.classList.remove("fechando");
    concluir();
    return;
  }
  cancelarAnimacaoModalCartao();
  fundo.classList.remove("fechando"); // resto de um fechamento interrompido
  // Continuidade (11): o modal encolhe de volta para o cartão. Sem
  // cartão visível, ou com movimento reduzido, fecha direto.
  const modalEl = fundo.querySelector(".modal");
  const cartaoEl = cartaoId ? document.querySelector('[data-cartao-id="' + cartaoId + '"]') : null;
  if (!movimentoReduzido() && modalEl && cartaoEl) {
    const flip = calcularFlip(cartaoEl.getBoundingClientRect(), modalEl.getBoundingClientRect());
    if (flip) {
      fundo.classList.add("fechando");
      const token = tokenFechamentoModal;
      animacaoModalCartao = modalEl.animate(
        [{ transform: "none", opacity: 1 }, { transform: transformacaoFlip(flip), opacity: 0 }],
        { duration: 200, easing: "cubic-bezier(.4, 0, .2, 1)" }
      );
      animacaoModalCartao.onfinish = () => {
        animacaoModalCartao = null;
        if (timerFecharModalCartao) { clearTimeout(timerFecharModalCartao); timerFecharModalCartao = 0; }
        fundo.classList.remove("aberto");
        fundo.classList.remove("fechando");
        concluir();
      };
      animacaoModalCartao.oncancel = () => { animacaoModalCartao = null; };
      timerFecharModalCartao = setTimeout(() => {
        timerFecharModalCartao = 0;
        if (token !== tokenFechamentoModal) return;
        if (fundo.classList.contains("aberto")) {
          fundo.classList.remove("aberto");
          fundo.classList.remove("fechando");
          concluir();
        }
      }, 300);
      return;
    }
  }
  fundo.classList.remove("aberto");
  fundo.classList.remove("fechando");
  concluir();
}

async function salvarModalCartao() {
  if (!cartaoAberto) return;
  const titulo = $("#campo-titulo").value.trim();
  if (!titulo) { toast("O título é obrigatório.", true); return; }
  const prazo = $("#campo-prazo").value || null;
  const colunaEscolhida = Number($("#campo-coluna").value);
  try {
    await api("/api/cartoes/" + cartaoAberto.id, "PUT", {
      titulo,
      descricao: $("#campo-descricao").value,
      prioridade: $("#campo-prioridade").value,
      dataLimite: prazo,
      removerDataLimite: prazo === null,
    });
    const colunaAtual = quadro.colunas.find((c) => c.cartoes.some((k) => k.id === cartaoAberto.id));
    if (colunaAtual && colunaAtual.id !== colunaEscolhida) {
      await api("/api/cartoes/" + cartaoAberto.id + "/mover", "PUT", { colunaId: colunaEscolhida, posicao: 9999 });
    }
    fecharModalCartao(true);
    toast("Cartão salvo.");
  } catch (e) { erroApi(e); }
}

async function excluirModalCartao() {
  if (!cartaoAberto) return;
  if (!confirm('Excluir o cartão "' + cartaoAberto.titulo + '"?')) return;
  try {
    await api("/api/cartoes/" + cartaoAberto.id, "DELETE");
    // Recarrega ao concluir o fechamento (o cartão some do quadro) e
    // o foco pousa no seletor, já que o cartão abridor não existe mais.
    fecharModalCartao(true);
    toast("Cartão excluído.");
    atualizarSino();
  } catch (e) { erroApi(e); }
}

/* ------------------------- Detalhe: subtarefas, comentários, anexos ------------------------- */

let detalheMudou = false; // o quadro atrás do modal precisa recarregar

function formatarTamanho(bytes) {
  if (bytes < 1024) return bytes + " B";
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1).replace(".", ",") + " KiB";
  return (bytes / (1024 * 1024)).toFixed(1).replace(".", ",") + " MiB";
}

function formatarDataHora(ms) {
  return new Date(ms).toLocaleString("pt-BR", {
    day: "2-digit", month: "2-digit", year: "numeric", hour: "2-digit", minute: "2-digit",
  });
}

/** Rebusca o detalhe do cartão aberto e redesenha as três seções. */
async function recarregarDetalhe() {
  if (!cartaoAberto) return;
  cartaoAberto = await api("/api/cartoes/" + cartaoAberto.id);
  renderizarDetalheCartao();
  detalheMudou = true;
}

function renderizarDetalheCartao() {
  renderizarSubtarefas();
  renderizarComentarios();
  renderizarAnexos();
}

function renderizarSubtarefas() {
  const box = $("#lista-subtarefas");
  box.innerHTML = "";
  const subs = cartaoAberto.subtarefas || [];
  const feitas = subs.filter((s) => s.concluida).length;
  $("#progresso-subtarefas").textContent = subs.length ? feitas + "/" + subs.length : "";
  // Barra de progresso (o "gráfico" do app): ao abrir o detalhe ela
  // se preenche de forma gradual, em vez de aparecer pronta. Em
  // atualizações (ex.: marcar uma subtarefa) ela só desliza do
  // valor atual para o novo.
  const barra = $("#barra-progresso-subtarefas");
  const preenchimento = $("#preenchimento-subtarefas");
  if (subs.length === 0) {
    barra.hidden = true;
    preenchimento.style.width = "0";
  } else {
    const alvo = Math.round((feitas / subs.length) * 100) + "%";
    if (barra.hidden) {
      barra.hidden = false;
      preenchimento.style.transition = "none";
      preenchimento.style.width = "0";
      void preenchimento.offsetWidth;
      preenchimento.style.transition = "";
      requestAnimationFrame(() => { preenchimento.style.width = alvo; });
    } else {
      preenchimento.style.width = alvo;
    }
  }
  if (subs.length === 0) {
    const vazio = document.createElement("div");
    vazio.className = "detalhe-vazio";
    vazio.textContent = "Nenhuma subtarefa ainda.";
    box.appendChild(vazio);
    return;
  }
  for (const s of subs) {
    const linha = document.createElement("div");
    linha.className = "subtarefa" + (s.concluida ? " concluida" : "");
    const cb = document.createElement("input");
    cb.type = "checkbox";
    cb.checked = s.concluida;
    cb.setAttribute("aria-label", "Marcar subtarefa como concluída");
    cb.addEventListener("change", async () => {
      try {
        await api("/api/subtarefas/" + s.id + "/alternar", "PUT");
        await recarregarDetalhe();
      } catch (e) { erroApi(e); await recarregarDetalhe(); }
    });
    const titulo = document.createElement("span");
    titulo.className = "titulo";
    titulo.textContent = s.titulo;
    titulo.title = "Clique para renomear";
    titulo.tabIndex = 0;
    titulo.setAttribute("role", "button");
    titulo.setAttribute("aria-label", "Renomear subtarefa " + s.titulo);
    titulo.addEventListener("click", () => editarTituloSubtarefa(linha, s));
    titulo.addEventListener("keydown", (ev) => {
      if (ev.key === "Enter" || ev.key === " ") { ev.preventDefault(); editarTituloSubtarefa(linha, s); }
    });
    const del = document.createElement("button");
    del.type = "button";
    del.className = "btn-remover";
    del.textContent = "×";
    del.setAttribute("aria-label", "Excluir subtarefa");
    del.addEventListener("click", async () => {
      try {
        await api("/api/subtarefas/" + s.id, "DELETE");
        await recarregarDetalhe();
      } catch (e) { erroApi(e); }
    });
    linha.append(cb, titulo, del);
    box.appendChild(linha);
  }
}

function editarTituloSubtarefa(linha, subtarefa) {
  const span = linha.querySelector(".titulo");
  const input = document.createElement("input");
  input.type = "text";
  input.maxLength = 200;
  input.value = subtarefa.titulo;
  span.replaceWith(input);
  input.focus();
  input.select();
  let resolvido = false;
  const salvar = async () => {
    if (resolvido) return;
    resolvido = true;
    const novo = input.value.trim();
    if (!novo || novo === subtarefa.titulo) { renderizarSubtarefas(); return; }
    try {
      await api("/api/subtarefas/" + subtarefa.id, "PUT", { titulo: novo });
      await recarregarDetalhe();
    } catch (e) { erroApi(e); renderizarSubtarefas(); }
  };
  input.addEventListener("keydown", (ev) => {
    if (ev.key === "Enter") salvar();
    else if (ev.key === "Escape") { resolvido = true; renderizarSubtarefas(); }
  });
  input.addEventListener("blur", salvar);
}

async function adicionarSubtarefa() {
  if (!cartaoAberto) return;
  const input = $("#campo-nova-subtarefa");
  const titulo = input.value.trim();
  if (!titulo) return;
  try {
    await api("/api/cartoes/" + cartaoAberto.id + "/subtarefas", "POST", { titulo });
    input.value = "";
    await recarregarDetalhe();
  } catch (e) { erroApi(e); }
}

function renderizarComentarios() {
  const box = $("#lista-comentarios");
  box.innerHTML = "";
  const lista = cartaoAberto.comentarios || [];
  if (lista.length === 0) {
    const vazio = document.createElement("div");
    vazio.className = "detalhe-vazio";
    vazio.textContent = "Nenhum comentário ainda.";
    box.appendChild(vazio);
    return;
  }
  for (const c of lista) {
    const el = document.createElement("div");
    el.className = "comentario";
    const texto = document.createElement("div");
    texto.className = "texto";
    texto.textContent = c.texto;
    const rodape = document.createElement("div");
    rodape.className = "rodape";
    const data = document.createElement("span");
    data.className = "data";
    data.textContent = formatarDataHora(c.createdAt);
    const del = document.createElement("button");
    del.type = "button";
    del.className = "btn-remover";
    del.textContent = "×";
    del.setAttribute("aria-label", "Excluir comentário");
    del.addEventListener("click", async () => {
      try {
        await api("/api/comentarios/" + c.id, "DELETE");
        await recarregarDetalhe();
      } catch (e) { erroApi(e); }
    });
    rodape.append(data, del);
    el.append(texto, rodape);
    box.appendChild(el);
  }
}

async function adicionarComentario() {
  if (!cartaoAberto) return;
  const input = $("#campo-novo-comentario");
  const texto = input.value.trim();
  if (!texto) { toast("Escreva o comentário.", true); return; }
  try {
    await api("/api/cartoes/" + cartaoAberto.id + "/comentarios", "POST", { texto });
    input.value = "";
    await recarregarDetalhe();
  } catch (e) { erroApi(e); }
}

function renderizarAnexos() {
  const box = $("#lista-anexos");
  box.innerHTML = "";
  const lista = cartaoAberto.anexos || [];
  if (lista.length === 0) {
    const vazio = document.createElement("div");
    vazio.className = "detalhe-vazio";
    vazio.textContent = "Nenhum anexo ainda.";
    box.appendChild(vazio);
    return;
  }
  for (const a of lista) {
    const el = document.createElement("div");
    el.className = "anexo";
    // O link abre o arquivo numa nova aba, no visualizador nativo do
    // navegador (foto/PDF com `inline` no backend). Funciona porque a
    // sessão vai no cookie (lote 3): o navegador envia o cookie na
    // navegação — um link simples nunca carregaria o token. Imagens
    // ganham miniatura (o próprio download, servido como imagem).
    const link = document.createElement("a");
    link.href = "/api/anexos/" + a.id;
    link.title = "Abrir " + a.nome;
    link.target = "_blank";
    link.rel = "noopener";
    if ((a.tipoMime || "").startsWith("image/")) {
      const mini = document.createElement("img");
      mini.className = "anexo-miniatura";
      mini.src = "/api/anexos/" + a.id;
      mini.alt = "";
      link.appendChild(mini);
    }
    const nome = document.createElement("span");
    nome.textContent = a.nome;
    link.appendChild(nome);
    const tam = document.createElement("span");
    tam.className = "tamanho";
    tam.textContent = formatarTamanho(a.tamanho);
    const del = document.createElement("button");
    del.type = "button";
    del.className = "btn-remover";
    del.textContent = "×";
    del.setAttribute("aria-label", "Excluir anexo");
    del.addEventListener("click", async () => {
      try {
        await api("/api/anexos/" + a.id, "DELETE");
        await recarregarDetalhe();
      } catch (e) { erroApi(e); }
    });
    el.append(link, tam, del);
    box.appendChild(el);
  }
}

async function enviarAnexo(arquivo) {
  if (!cartaoAberto || !arquivo) return;
  if (modoDemonstracao) { toast("Anexos indisponíveis na demonstração.", true); return; }
  const form = new FormData();
  form.append("arquivo", arquivo);
  try {
    const res = await fetch("/api/cartoes/" + cartaoAberto.id + "/anexos", { method: "POST", credentials: "include", body: form });
    if (res.status === 401) {
      mostrarLogin();
      throw new Error("Sessão expirada. Faça login novamente.");
    }
    const dados = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(dados.erro || ("Erro " + res.status));
    toast("Anexo enviado.");
    await recarregarDetalhe();
  } catch (e) { erroApi(e); }
}

/* ------------------------- Modal de novo quadro ------------------------- */

function renderizarCoresNovoQuadro() {
  const el = $("#cores-novo-quadro");
  // Redesenhar as cores remove o botão focado: se o foco estava
  // nelas (escolha por teclado), devolve para a cor selecionada.
  const focoEstavaNasCores = el.contains(document.activeElement);
  el.innerHTML = "";
  for (const [indice, cor] of CORES_QUADRO.entries()) {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "cor-dot" + (corEscolhida === cor ? " ativa" : "");
    b.style.backgroundColor = cor;
    b.setAttribute("aria-label", "Cor de fundo " + (CORES_QUADRO_NOMES[indice] || cor));
    b.setAttribute("aria-pressed", corEscolhida === cor ? "true" : "false");
    b.addEventListener("click", () => { corEscolhida = cor; renderizarCoresNovoQuadro(); });
    el.appendChild(b);
  }
  if (focoEstavaNasCores) {
    const selecionada = el.querySelector(".cor-dot.ativa");
    if (selecionada) selecionada.focus();
  }
}

function abrirModalNovoQuadro(retornoFoco) {
  $("#novo-nome").value = "";
  modeloEscolhido = "branco";
  corEscolhida = CORES_QUADRO[0];
  document.querySelectorAll("#modelo-opcoes .modelo-opcao").forEach((el) => {
    el.classList.toggle("selecionado", el.dataset.modelo === modeloEscolhido);
  });
  renderizarCoresNovoQuadro();
  registrarAberturaModal($("#modal-novo-quadro"), retornoFoco);
  $("#modal-novo-quadro").classList.add("aberto");
  $("#novo-nome").focus();
}

function fecharModalNovoQuadro(restaurarFoco = true) {
  const fundo = $("#modal-novo-quadro");
  const estavaAberto = fundo.classList.contains("aberto");
  fundo.classList.remove("aberto");
  if (estavaAberto) {
    if (restaurarFoco) registrarFechamentoModal(fundo);
    else removerRegistroModal(fundo);
  }
}

async function criarQuadro() {
  const nome = $("#novo-nome").value.trim();
  if (!nome) { toast("Dê um nome ao quadro.", true); $("#novo-nome").focus(); return; }
  try {
    const novo = await api("/api/quadros", "POST", { nome, modelo: modeloEscolhido, cor: corEscolhida });
    // Sem devolver ao abridor: a tela muda para o quadro novo (a tela
    // vazia some) — o foco pousa no seletor de quadros.
    fecharModalNovoQuadro(false);
    toast("Quadro criado.");
    await carregarQuadros();
    await abrirQuadro(novo.id);
    seletorEl.focus();
  } catch (e) { erroApi(e); }
}

/* ------------------------- Compartilhar ------------------------- */

/* Primeira experiência guiada: conta real sem nenhum quadro vê a
   tela vazia com a opção de criar o quadro modelo Consultório
   Médico em um clique — o app depois do login não é só uma tela
   vazia. Usa a mesma API de criação de quadro (POST /api/quadros
   com modelo "consultorio"). */
async function criarQuadroModelo() {
  try {
    const novo = await api("/api/quadros", "POST", { nome: "Consultório Médico", modelo: "consultorio", cor: CORES_QUADRO[0] });
    toast("Quadro modelo criado.");
    await carregarQuadros();
    await abrirQuadro(novo.id);
  } catch (e) { erroApi(e); }
}

function abrirModalCompartilhar(retornoFoco) {
  if (!quadro) return;
  $("#link-compartilhar").value = location.origin + location.pathname + "?quadro=" + quadro.id;
  registrarAberturaModal($("#modal-compartilhar"), retornoFoco);
  $("#modal-compartilhar").classList.add("aberto");
  $("#link-compartilhar").focus();
  $("#link-compartilhar").select();
}

function fecharModalCompartilhar(restaurarFoco = true) {
  const fundo = $("#modal-compartilhar");
  const estavaAberto = fundo.classList.contains("aberto");
  fundo.classList.remove("aberto");
  if (estavaAberto) {
    if (restaurarFoco) registrarFechamentoModal(fundo);
    else removerRegistroModal(fundo);
  }
}

async function copiarLink() {
  const link = $("#link-compartilhar").value;
  try {
    await navigator.clipboard.writeText(link);
    toast("Link copiado.");
  } catch (e) {
    const input = $("#link-compartilhar");
    input.focus();
    input.select();
    try {
      document.execCommand("copy");
      toast("Link copiado.");
    } catch (e2) {
      toast("Não foi possível copiar. Selecione o link manualmente.", true);
    }
  }
}

/* ------------------------- Configurações ------------------------- */

async function abrirModalConfig(retornoFoco) {
  if (modoDemonstracao) { toast("As configurações da conta não estão disponíveis na demonstração.", true); return; }
  // Abridor capturado antes da busca das estatísticas.
  const retornoCapturado = retornoFoco && retornoFoco.nodeType === 1
    ? retornoFoco : document.activeElement;
  // A senha de confirmação só existe para conta de e-mail+senha;
  // conta só-Google não tem senha — o campo some.
  const temSenhaExcluir = usuarioAtual && usuarioAtual.provider === "email";
  $("#senha-excluir-conta").hidden = !temSenhaExcluir;
  $("#senha-excluir-conta").value = "";
  try {
    const ativos = await api("/api/quadros");
    const arquivados = await api("/api/quadros/arquivados");
    const totalCartoes = ativos.reduce((n, q) => n + (q.totalCartoes || 0), 0)
      + arquivados.reduce((n, q) => n + (q.totalCartoes || 0), 0);
    $("#config-stats").textContent =
      ativos.length + (ativos.length === 1 ? " quadro ativo" : " quadros ativos") +
      " · " + arquivados.length + (arquivados.length === 1 ? " arquivado" : " arquivados") +
      " · " + totalCartoes + (totalCartoes === 1 ? " cartão" : " cartões");
  } catch (e) {
    $("#config-stats").textContent = "Não foi possível carregar.";
  }
  registrarAberturaModal($("#modal-config"), retornoCapturado);
  $("#modal-config").classList.add("aberto");
  focarPrimeiroModal($("#modal-config"));
}

function fecharModalConfig(restaurarFoco = true) {
  const fundo = $("#modal-config");
  const estavaAberto = fundo.classList.contains("aberto");
  fundo.classList.remove("aberto");
  if (estavaAberto) {
    if (restaurarFoco) registrarFechamentoModal(fundo);
    else removerRegistroModal(fundo);
  }
}

/* Trocar a senha (revoga TODAS as sessões, inclusive a atual) e
   encerrar as outras sessões — painel Configurações. */
async function trocarSenha() {
  const senhaAtual = $("#senha-atual").value;
  const novaSenha = $("#senha-nova").value;
  if (!senhaAtual || !novaSenha) { toast("Informe a senha atual e a nova.", true); return; }
  try {
    await api("/api/auth/trocar-senha", "POST", { senhaAtual, novaSenha });
    $("#senha-atual").value = "";
    $("#senha-nova").value = "";
    // Sem devolver foco ao abridor: a tela seguinte é o login.
    fecharModalConfig(false);
    toast("Senha alterada. Entre novamente com a senha nova.");
    // A troca revogou todas as sessões, inclusive esta.
    usuarioAtual = null;
    quadro = null; quadros = [];
    mostrarLogin();
    $("#btn-mostrar-email").focus();
  } catch (e) { toast(e.message || "Não foi possível trocar a senha.", true); }
}

async function revogarOutrasSessoes() {
  try {
    const res = await api("/api/auth/revogar-todas", "POST", {});
    toast(res.mensagem || "Outras sessões encerradas.");
  } catch (e) { toast(e.message || "Não foi possível encerrar as outras sessões.", true); }
}

/* Excluir a conta e todos os dados dela (DELETE /api/auth/conta).
   Dois passos: a senha atual (só para conta de e-mail+senha) e o
   diálogo de confirmação. Depois da exclusão a sessão morreu — volta
   para a tela de login. */
async function excluirConta() {
  const temSenha = usuarioAtual && usuarioAtual.provider === "email";
  const senhaAtual = temSenha ? $("#senha-excluir-conta").value : "";
  if (temSenha && !senhaAtual) { toast("Informe a senha atual para excluir a conta.", true); return; }
  if (!confirm("Excluir a sua conta definitivamente? Todos os seus quadros, listas, cartões, subtarefas, comentários e anexos serão apagados e não há como recuperar.")) return;
  try {
    await api("/api/auth/conta", "DELETE", temSenha ? { senhaAtual } : {});
    $("#senha-excluir-conta").value = "";
    // Sem devolver foco ao abridor: a tela seguinte é o login.
    fecharModalConfig(false);
    toast("Conta excluída.");
    // A conta e a sessão morreram: volta para a tela de login.
    usuarioAtual = null;
    quadro = null; quadros = [];
    mostrarLogin();
    $("#btn-mostrar-email").focus();
  } catch (e) { toast(e.message || "Não foi possível excluir a conta.", true); }
}

/* ------------------------- Eventos globais ------------------------- */

seletorEl.addEventListener("change", () => {
  if (seletorEl.value === "__novo__") {
    if (quadro) seletorEl.value = String(quadro.id);
    abrirModalNovoQuadro(seletorEl);
    return;
  }
  abrirQuadro(Number(seletorEl.value));
});
$("#btn-novo-quadro-vazio").addEventListener("click", (ev) => abrirModalNovoQuadro(ev.currentTarget));
$("#btn-modelo-consultorio-vazio").addEventListener("click", criarQuadroModelo);
$("#btn-cancelar-novo-quadro").addEventListener("click", fecharModalNovoQuadro);
$("#btn-criar-quadro").addEventListener("click", criarQuadro);
$("#novo-nome").addEventListener("keydown", (ev) => { if (ev.key === "Enter") criarQuadro(); });
document.querySelectorAll("#modelo-opcoes .modelo-opcao").forEach((el) => {
  el.addEventListener("click", () => {
    modeloEscolhido = el.dataset.modelo;
    document.querySelectorAll("#modelo-opcoes .modelo-opcao").forEach((o) => o.classList.toggle("selecionado", o === el));
  });
});
$("#btn-compartilhar").addEventListener("click", (ev) => abrirModalCompartilhar(ev.currentTarget));
$("#btn-copiar-link").addEventListener("click", copiarLink);
$("#btn-fechar-compartilhar").addEventListener("click", fecharModalCompartilhar);
$("#btn-mais").addEventListener("click", abrirMenuMais);
quadroEl.addEventListener("scroll", atualizarFadeQuadro);
window.addEventListener("resize", atualizarFadeQuadro);
$("#btn-fechar-cartao").addEventListener("click", fecharModalCartao);
$("#btn-alternar-descricao").addEventListener("click", alternarPreviaDescricao);
$("#btn-fechar-cartoes-arquivados").addEventListener("click", fecharModalCartoesArquivados);
$("#modal-cartoes-arquivados").addEventListener("click", (ev) => { if (ev.target === ev.currentTarget) fecharModalCartoesArquivados(); });
$("#btn-salvar-cartao").addEventListener("click", salvarModalCartao);
$("#btn-excluir-cartao").addEventListener("click", excluirModalCartao);
$("#modal-cartao").addEventListener("click", (ev) => { if (ev.target === ev.currentTarget) fecharModalCartao(); });
$("#campo-nova-subtarefa").addEventListener("keydown", (ev) => {
  if (ev.key === "Enter") { ev.preventDefault(); adicionarSubtarefa(); }
});
$("#btn-adicionar-comentario").addEventListener("click", adicionarComentario);
$("#campo-novo-comentario").addEventListener("keydown", (ev) => {
  if (ev.key === "Enter") { ev.preventDefault(); adicionarComentario(); }
});
$("#campo-anexo").addEventListener("change", (ev) => {
  const arquivo = ev.target.files && ev.target.files[0];
  ev.target.value = "";
  if (arquivo) enviarAnexo(arquivo);
});
$("#modal-novo-quadro").addEventListener("click", (ev) => { if (ev.target === ev.currentTarget) fecharModalNovoQuadro(); });
$("#modal-compartilhar").addEventListener("click", (ev) => { if (ev.target === ev.currentTarget) fecharModalCompartilhar(); });
$("#modal-config").addEventListener("click", (ev) => { if (ev.target === ev.currentTarget) fecharModalConfig(); });

$("#nav-quadros").addEventListener("click", async () => {
  fecharSidebar();
  mostrarVisaoQuadros();
  animarTrocaDeTela();
  if (quadro) { proximaEntradaCartoes = true; renderizarQuadro(); } else mostrarVazio();
});
$("#nav-arquivados").addEventListener("click", mostrarArquivados);
window.addEventListener("resize", () => moverDestaqueNav(false));
$("#nav-config").addEventListener("click", (ev) => { const abridor = ev.currentTarget; fecharSidebar(); abrirModalConfig(abridor); });
$("#btn-fechar-config").addEventListener("click", fecharModalConfig);
$("#btn-esquecer-quadro").addEventListener("click", () => {
  localStorage.removeItem("fluxo-quadro-atual");
  toast("Quadro atual esquecido.");
});
$("#btn-trocar-senha").addEventListener("click", trocarSenha);
$("#senha-nova").addEventListener("keydown", (ev) => { if (ev.key === "Enter") trocarSenha(); });
$("#btn-revogar-outras").addEventListener("click", revogarOutrasSessoes);
$("#btn-excluir-conta").addEventListener("click", excluirConta);
$("#btn-tema-claro").addEventListener("click", () => aplicarTema("claro"));
$("#btn-tema-escuro").addEventListener("click", () => aplicarTema("escuro"));
$("#btn-tema-claro-modal").addEventListener("click", () => aplicarTema("claro"));
$("#btn-tema-escuro-modal").addEventListener("click", () => aplicarTema("escuro"));

$("#btn-menu-lateral").addEventListener("click", abrirSidebar);
$("#fundo-sidebar").addEventListener("click", fecharSidebar);

$("#btn-login-google").addEventListener("click", () => {
  // Só vira "último acesso" depois que a sessão do Google é confirmada.
  try { sessionStorage.setItem(CHAVE_ULTIMO_ACESSO_PENDENTE, "google"); } catch (e) { /* sem storage */ }
  location.href = "/api/auth/google";
});
$("#btn-mostrar-email").addEventListener("click", mostrarFormularioEmail);
$("#btn-voltar-acoes-login").addEventListener("click", () => {
  mostrarErroLogin("");
  mostrarAcoesLogin(true);
});
$("#btn-login-email").addEventListener("click", fazerLogin);
$("#btn-ver-demonstracao").addEventListener("click", entrarDemonstracao);
$("#login-email").addEventListener("keydown", (ev) => { if (ev.key === "Enter") fazerLogin(); });
$("#login-senha").addEventListener("keydown", (ev) => { if (ev.key === "Enter") fazerLogin(); });
$("#btn-ir-criar-conta").addEventListener("click", () => mostrarPainelLogin("criar-conta"));
$("#btn-ir-esqueci-senha").addEventListener("click", () => mostrarPainelLogin("esqueci"));
$("#btn-criar-conta").addEventListener("click", criarConta);
$("#cadastro-senha").addEventListener("keydown", (ev) => { if (ev.key === "Enter") criarConta(); });
$("#btn-verificar-codigo").addEventListener("click", verificarCodigo);
$("#codigo-verificacao").addEventListener("keydown", (ev) => { if (ev.key === "Enter") verificarCodigo(); });
$("#btn-reenviar-codigo").addEventListener("click", reenviarCodigo);
$("#btn-esqueci-enviar").addEventListener("click", pedirRedefinicao);
$("#esqueci-email").addEventListener("keydown", (ev) => { if (ev.key === "Enter") pedirRedefinicao(); });
$("#btn-redefinir-senha").addEventListener("click", redefinirSenha);
$("#redefinir-senha").addEventListener("keydown", (ev) => { if (ev.key === "Enter") redefinirSenha(); });
$("#btn-voltar-login-1").addEventListener("click", () => mostrarPainelLogin("login"));
$("#btn-voltar-login-2").addEventListener("click", () => mostrarPainelLogin("login"));
$("#btn-voltar-login-3").addEventListener("click", () => mostrarPainelLogin("login"));
$("#btn-voltar-login-4").addEventListener("click", () => mostrarPainelLogin("login"));
$("#btn-perfil").addEventListener("click", abrirMenuPerfil);

/* Placeholder da busca: no celular o texto longo cortava ("Busc");
   "Buscar" cabe. No desktop o placeholder original fica. */
const buscaPlaceholderOriginal = buscaEl.placeholder;
const buscaEstreita = window.matchMedia("(max-width: 768px)");
function ajustarPlaceholderBusca() {
  buscaEl.placeholder = buscaEstreita.matches ? "Buscar" : buscaPlaceholderOriginal;
}
ajustarPlaceholderBusca();
if (buscaEstreita.addEventListener) buscaEstreita.addEventListener("change", ajustarPlaceholderBusca);

// Desktop fiel às referências: a busca mora no topo da sidebar
// (Linear/Flowboard); no celular ela volta para a navbar, onde a
// sidebar fica recolhida. É o mesmo elemento (IDs e listeners
// preservados), só muda o pai conforme a largura da tela.
const buscaDesktop = window.matchMedia("(min-width: 1025px)");
function posicionarBusca() {
  const busca = document.querySelector(".busca");
  const slot = document.querySelector("#sidebar-busca");
  const navbar = document.querySelector(".navbar");
  const sino = document.querySelector("#btn-notificacoes");
  if (!busca || !slot || !navbar || !sino) return;
  if (buscaDesktop.matches) slot.appendChild(busca);
  else navbar.insertBefore(busca, sino);
}
posicionarBusca();
if (buscaDesktop.addEventListener) buscaDesktop.addEventListener("change", posicionarBusca);

buscaEl.addEventListener("input", aplicarBusca);
$("#btn-limpar-busca").addEventListener("click", () => { limparBusca(); buscaEl.focus(); });
$("#btn-limpar-busca-vazia").addEventListener("click", () => { limparBusca(); buscaEl.focus(); });
buscaEl.addEventListener("keydown", (ev) => {
  if (ev.key === "Escape") { limparBusca(); buscaEl.blur(); }
});

$("#btn-notificacoes").addEventListener("click", abrirPainelNotificacoes);
$("#btn-criacao-rapida").addEventListener("click", () => {
  if (!quadro) { toast("Crie um quadro primeiro.", true); return; }
  if (modoVisao === "lista") alternarVisao("kanban");
  const btn = document.querySelector(".coluna .btn-adicionar-cartao");
  if (btn) btn.click();
  else toast("Crie uma lista primeiro.", true);
});

$("#btn-visao-kanban").addEventListener("click", () => alternarVisao("kanban"));
$("#btn-visao-lista").addEventListener("click", () => alternarVisao("lista"));

/* Fecha só o modal do topo (o Esc não fecha menu/sidebar junto, nem
   todos os modais de uma vez). Inclui cartões arquivados, que antes
   não fechava com Esc. Devolve true se havia modal aberto. */
function fecharModalAtual() {
  const atual = entradaModalAtual();
  if (!atual) return false;
  switch (atual.fundo.id) {
    case "modal-cartao": fecharModalCartao(); break;
    case "modal-novo-quadro": fecharModalNovoQuadro(); break;
    case "modal-cartoes-arquivados": fecharModalCartoesArquivados(); break;
    case "modal-compartilhar": fecharModalCompartilhar(); break;
    case "modal-config": fecharModalConfig(); break;
    default:
      atual.fundo.classList.remove("aberto");
      registrarFechamentoModal(atual.fundo, atual.id ? atual : null);
      break;
  }
  return true;
}

document.addEventListener("keydown", (ev) => {
  if (ev.key === "Tab") {
    prenderFocoModal(ev);
    return;
  }
  if (ev.key === "Escape") {
    if (fecharModalAtual()) return;
    fecharMenu(); fecharSidebar();
  }
});

aplicarTema(localStorage.getItem("fluxo-tema") === "escuro" ? "escuro" : "claro");
atualizarAlternador();
iniciarApp();

/* Aviso de cookies: só cookies/armazenamento essenciais (sessão e
   preferências), sem rastreamento. Aparece até a pessoa dispensar;
   a dispensa fica salva neste navegador (fluxo-cookies-aceito). */
try {
  if (localStorage.getItem("fluxo-cookies-aceito") !== "1") {
    $("#aviso-cookies").hidden = false;
  }
} catch (e) { /* sem storage: não mostra de novo a cada carga */ }
$("#btn-aceitar-cookies").addEventListener("click", () => {
  try { localStorage.setItem("fluxo-cookies-aceito", "1"); } catch (e) { /* sem storage */ }
  $("#aviso-cookies").hidden = true;
});

/* PWA: registra o service worker (/sw.js) para o app ser instalável
   na tela inicial. Só rede (o worker não cacheia nada) — o registro
   é o que permite ao navegador oferecer "Instalar aplicativo". */
if ("serviceWorker" in navigator) {
  window.addEventListener("load", () => {
    navigator.serviceWorker.register("/sw.js").catch(() => {
      /* Sem service worker o app continua funcionando normal. */
    });
  });
}
