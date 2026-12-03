# forge-bridge

Ponte **headless** para a engine de regras [Card-Forge/forge](https://github.com/Card-Forge/forge)
(o Forge MTG).

Carrega a engine num **JVM quente** e expõe operações via **JSON-RPC em
localhost**. É a Camada 2 do
[`card-forge-mcp`](https://github.com/britalodev/card-forge-mcp): com a ponte,
uma simulação não paga os ~25 s de boot de JVM.

```
card-forge-mcp (Python, MIT)
        │  HTTP POST http://127.0.0.1:<porta>/rpc
        │  Authorization: Bearer <token do state-file>
        ▼
forge-bridge (Java, GPL-3.0)  ── carrega ──▶  Card-Forge/forge (GPL-3.0)
```

> ## ⚖️ Licença
>
> Este artefato é **GPL-3.0**: ele linka o Card-Forge/forge, que é GPL-3.0.
> O wrapper MCP (`card-forge-mcp`) é MIT e apenas **executa** este processo —
> nenhum bytecode GPL é embutido no wrapper.

---

## Métodos RPC

| Método | O que faz |
|---|---|
| `health` | estado do bridge: cartas carregadas, tempo de boot |
| `card.lookup` | ficha da carta no catálogo da engine |
| `deck.conformance` | conformidade autoritativa do deck no formato pedido |
| `match.simulate` | simula partidas IA x IA e devolve o resultado estruturado |

O servidor escuta **apenas em `127.0.0.1`** e exige um token Bearer gerado na
largada. A porta e o token são gravados num *state-file* que o cliente Python
lê para se descobrir:

```json
{"port": 49874, "token": "iTmAqKcKbWAXhj5SOfFjUSXuFrJWYeXj", "pid": 186224, "started_at": 1796318066700}
```

---

## Compilação

O `forge-all` é um artefato **local**: o `jar-with-dependencies` do release do
Card-Forge publicado no Maven local com coordenadas próprias.

### 1. Publicar o `forge-all`

Baixe o release da engine e publique o jar como artefato Maven local:

```bash
VERSION=2.0.16
RELEASE_URL="https://github.com/Card-Forge/forge/releases/download/forge-$VERSION/forge-installer-$VERSION.tar.bz2"

mkdir -p /tmp/forge && tar -xjf "$RELEASE_URL" -C /tmp/forge
JAR=$(find /tmp/forge -name "forge-gui-desktop-$VERSION-jar-with-dependencies.jar" | head -1)

mvn install:install-file \
  -Dfile="$JAR" \
  -DpomFile=forge-all.pom \
  -DgroupId=net.cardforge -DartifactId=forge-all -Dversion=$VERSION -Dpackaging=jar
```

### 2. Compilar a ponte

```bash
git clone https://github.com/britalodev/forge-bridge.git
cd forge-bridge
mvn package
# -> target/forge-bridge.jar
```

---

## Docker

```bash
docker build -t forge-bridge:0.1.0 .
```

A imagem já traz o JDK 17 e o `forge-all` instalado no repositório Maven
local. O jar sai em `target/forge-bridge.jar`.

---

## Executar

```bash
java -cp forge.jar;forge-bridge.jar net.cardforge.bridge.Main \
  --state-file <arquivo.json> \
  --cwd <dir de instalação do Card-Forge>
```

> ⚠️ O `--cwd` precisa apontar para o diretório de instalação do Card-Forge: a
> engine resolve `res/` (os scripts de carta) a partir do diretório de
> trabalho. Sem ele, a engine sobe mas não acha as cartas.

O processo escreve `BRIDGE_READY port=<porta>` no stderr quando está pronto.

---

## Releases

O jar é publicado como asset de release do GitHub, para o `card-forge-mcp`
baixar em containers (que não têm Maven):

```
https://github.com/britalodev/forge-bridge/releases/download/v0.1.0/forge-bridge.jar
```

O workflow de release (`.github/workflows/release.yml`) compila e publica
automaticamente a partir de uma tag `v*`.

---

## Estrutura

```
src/main/java/net/cardforge/bridge/
├─ Main.java        entrada: le os argumentos, sobe o servidor
├─ RpcServer.java   HTTP server em 127.0.0.1:0, token Bearer, state-file
├─ ForgeService.java  dispatch dos métodos RPC
└─ ForgeContext.java   carrega a engine e expõe o contexto
```

## Licença

GPL-3.0 — veja [LICENSE](LICENSE).
