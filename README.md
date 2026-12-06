# Fluxo — Quadro Kanban

**Fluxo** é um quadro Kanban real e funcional: crie quadros, organize o
trabalho em colunas e cartões, arraste cartões entre colunas e acompanhe
prazos e prioridades. Tudo salvo em SQLite — feche e reabra que continua
lá.

O projeto nasceu de uma engenharia reversa do conceito de Kanban
(cartões e colunas para controlar fluxos de trabalho), com o estudo de
caso de um consultório médico — e foi reconstruído do zero como produto,
não como exercício de aula.

> **v1 é uso individual, sem login.** Não há autenticação nem
> multiusuário ainda — isso está nos próximos passos. O app começa
> vazio, pronto para uso real: não há cartões nem quadros de demonstração.

## Funcionalidades

- **Quadros:** criar, renomear, excluir, trocar a cor de fundo, listar.
- **Colunas:** criar, renomear, excluir, reordenar (menu da coluna).
- **Cartões:** criar, editar (título, descrição, prioridade, data
  limite), mover entre colunas e reordenar por arrastar e soltar, excluir.
- **Modelos na criação do quadro** (só colunas, sem cartões falsos):
  - **Quadro em branco** — A fazer / Em andamento / Concluído.
  - **Consultório Médico** — Agendado / Triagem / Em consulta /
    Concluído / Cancelado.
- **Interface estilo Trello:** barra superior com o nome do quadro,
  fundo do quadro em cor (azul como padrão), colunas lado a lado com
  rolagem horizontal, cartões brancos arredondados, "+ Adicionar um
  cartão" no rodapé de cada coluna, "+ Adicionar outra lista", contador
  de cartões por coluna, modal de detalhe do cartão ao clicar e
  etiquetas de prioridade com cores (alta, média, baixa).

## Como rodar

### Com Gradle (recomendado)

```bash
gradle run
# abre http://localhost:8080
```

O banco é criado em `./fluxo.db`. Para outro caminho:

```bash
DB_PATH=/data/fluxo.db gradle run
```

### Com Docker

```bash
docker build -t fluxo .
docker run -p 8080:8080 -v fluxo-data:/data fluxo
```

> O build da imagem Docker **não foi validado nesta VM** (sem Docker
> disponível) — validar na máquina/CI antes do primeiro deploy.

### Variáveis de ambiente

| Variável | Padrão | Descrição |
| --- | --- | --- |
| `PORT` | `8080` | Porta do servidor |
| `DB_PATH` | `fluxo.db` | Caminho do banco SQLite |

## API

Base: `http://localhost:8080/api`. Todas as respostas são JSON.
Erros devolvem `{"erro": "..."}` com 400 (entrada inválida) ou 404
(recurso não encontrado).

| Método | Rota | Descrição |
| --- | --- | --- |
| `GET` | `/health` | `{"status":"ok"}` (com ping no banco) |
| `GET` | `/api/quadros` | Lista quadros com total de cartões |
| `POST` | `/api/quadros` | Cria quadro: `{nome, modelo: "branco" \| "consultorio", cor?}` |
| `GET` | `/api/quadros/{id}` | Quadro completo (colunas + cartões) |
| `PUT` | `/api/quadros/{id}` | Renomeia / troca a cor: `{nome?, cor?}` |
| `DELETE` | `/api/quadros/{id}` | Exclui o quadro (cascata) |
| `POST` | `/api/quadros/{id}/colunas` | Cria coluna: `{nome}` |
| `PUT` | `/api/colunas/{id}` | Renomeia / reordena: `{nome?, posicao?}` |
| `DELETE` | `/api/colunas/{id}` | Exclui a coluna (cascata) |
| `POST` | `/api/colunas/{id}/cartoes` | Cria cartão: `{titulo, descricao?, prioridade?, dataLimite?}` |
| `GET` | `/api/cartoes/{id}` | Detalhe do cartão |
| `PUT` | `/api/cartoes/{id}` | Edita: `{titulo?, descricao?, prioridade?, dataLimite?, removerDataLimite?}` |
| `DELETE` | `/api/cartoes/{id}` | Exclui o cartão |
| `PUT` | `/api/cartoes/{id}/mover` | Move: `{colunaId, posicao}` |

Prioridade: `baixa`, `media` ou `alta`. Data limite: `AAAA-MM-DD`.
Cor: hexadecimal `#RRGGBB`.

## Estrutura

```
fluxo/
├── build.gradle.kts            # Kotlin 2.4.21, Ktor 3.6.1, SQLite 3.54.1.0
├── settings.gradle.kts
├── Dockerfile / railway.json   # deploy (Railway)
├── src/main/kotlin/com/fluxo/
│   ├── Application.kt          # main + configuração do Ktor
│   ├── Database.kt             # SQLite + migrações (PRAGMA user_version)
│   ├── Modelos.kt              # DTOs, modelos de quadro, validação
│   ├── Repositorio.kt          # CRUD de quadros, colunas e cartões
│   └── Rotas.kt                # API REST
├── src/main/resources/static/
│   └── index.html              # frontend (arquivo único, sem build)
└── src/test/kotlin/com/fluxo/
    └── FluxoTest.kt            # 20 testes (JUnit 5)
```

## Testes

```bash
gradle test
```

> `./gradlew` **não existe** neste repositório (sem wrapper, igual ao
> Vendi) e o `gradle test` precisa rodar numa máquina com Gradle ou no
> CI antes de considerar um deploy validado — nesta VM a verificação
> usa `kotlinc` + JUnit Console (ver `~/workspace/fluxo-scripts/`).

Verificação local feita aqui: **20/20 testes** e **e2e 26/26**
(servidor no ar, API exercitada e persistência após reiniciar).

## Próximos passos (v2)

- Login multiusuário (email + senha, como no Vendi) e quadros por usuário.
- Membros e atribuição de cartões.
- Comentários e anexos nos cartões.
- Filtros e busca.
- Arquivar cartões em vez de excluir.
- Notificações de prazo.
