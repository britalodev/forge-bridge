# Imagem do forge-bridge (a ponte Java para a engine Card-Forge).
#
# Build:
#   docker build -t forge-bridge:0.1.0 .
#
# A ponte linka a engine (que e' GPL-3.0), entao ela e' GPL-3.0 tambem.
# Esta imagem tem as duas coisas: o JDK 17 e o jar da ponte ja compilado.
#
# A engine em si (o jar com as classes do Forge) NAO vem aqui: ela e' baixada
# em runtime pelo card-forge-mcp (o release tem 287 MB e nao faz sentido
# duplicar isso em cada imagem).
#
# Como o jar e' compilado contra a engine, o build precisa do jar da engine
# como dependência de compilacao. Ele vem do release do Card-Forge:

FROM maven:3.9-eclipse-temurin-17 AS builder

ARG FORGE_VERSION=2.0.16

# 1. baixa o release da engine e extrai o jar com as classes do Forge
RUN set -eux; \
    mkdir -p /tmp/forge; \
    curl -fsSL -o /tmp/forge.tar.bz2 \
      "https://github.com/Card-Forge/forge/releases/download/forge-${FORGE_VERSION}/forge-installer-${FORGE_VERSION}.tar.bz2"; \
    tar -xjf /tmp/forge.tar.bz2 -C /tmp/forge; \
    JAR=$(find /tmp/forge -name "forge-gui-desktop-*-jar-with-dependencies.jar" | head -1); \
    test -n "$JAR"; \
    cp "$JAR" /tmp/forge-all.jar; \
    rm -rf /tmp/forge /tmp/forge.tar.bz2

# 2. publica o jar como artefato Maven local (net.cardforge:forge-all)
COPY forge-all.pom /tmp/forge-all.pom
RUN mvn -B install:install-file \
      -Dfile=/tmp/forge-all.jar \
      -DpomFile=/tmp/forge-all.pom \
      -DgroupId=net.cardforge \
      -DartifactId=forge-all \
      -Dversion="${FORGE_VERSION}" \
      -Dpackaging=jar

# 3. compila a ponte
COPY pom.xml /build/pom.xml
COPY src/ /build/src/
RUN cd /build && mvn -B package -DskipTests

# ------------------------------------------------------------------ runtime
FROM eclipse-temurin:17-jre

LABEL org.opencontainers.image.title="forge-bridge" \
      org.opencontainers.image.description="Ponte headless JSON-RPC para a engine Card-Forge (GPL-3.0)" \
      org.opencontainers.image.licenses="GPL-3.0"

WORKDIR /app
COPY --from=builder /build/target/forge-bridge.jar /app/forge-bridge.jar

# A engine e' montada em /forge pelo card-forge-mcp; o --cwd do bridge aponta
# para o diretorio de instalacao dela.
VOLUME ["/forge"]

ENTRYPOINT ["java", "-cp", "/app/forge-bridge.jar", "net.cardforge.bridge.Main"]
