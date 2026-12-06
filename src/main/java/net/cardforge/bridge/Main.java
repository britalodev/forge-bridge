package net.cardforge.bridge;

import java.nio.file.Path;

/**
 * Entrada do bridge.
 *
 * <pre>
 * java -cp forge.jar;forge-bridge.jar net.cardforge.bridge.Main \
 *      --state-file &lt;arquivo.json&gt; --cwd &lt;dir de instalacao do Forge&gt;
 * </pre>
 *
 * O {@code --cwd} precisa apontar para o diretório de instalação do Card-Forge: a engine
 * resolve {@code res/} (os scripts de carta) a partir do diretório de trabalho.
 */
public final class Main {

    public static void main(final String[] args) throws Exception {
        String stateFile = "forge-bridge-state.json";
        String cwd = null;

        for (int i = 0; i < args.length - 1; i++) {
            switch (args[i]) {
                case "--state-file":
                    stateFile = args[++i];
                    break;
                case "--cwd":
                    cwd = args[++i];
                    break;
                default:
                    break;
            }
        }

        if (cwd != null) {
            final Path dir = Path.of(cwd).toAbsolutePath();
            // A JVM não deixa mudar o cwd do processo, mas o java.nio e o File usam
            // user.dir — que é lido no start. Se o processo já nasceu no diretório
            // certo (é o caso: o cliente spawna com cwd=install_dir), não há o que fazer.
            System.setProperty("user.dir", dir.toString());
        }

        // O log da engine vai para stderr; stdout fica limpo para o handshake.
        System.setOut(System.err);

        // Inicializa a engine ANTES de abrir o servidor RPC. O banco de
        // cartas e o que permite montar os decks: se a primeira
        // requisicao for um session.create sem a engine carregada, os decks
        // vem vazios ("menos de 2 decks validos"). O health() fica como
        // teste de vivacidade puro -- rapido, sem custo de boot.
        try {
            final long t0 = System.currentTimeMillis();
            ForgeContext.init();
            System.err.println("BRIDGE_ENGINE_READY cards=" + ForgeContext.cardCount()
                    + " ms=" + (System.currentTimeMillis() - t0));
        } catch (final RuntimeException e) {
            // segue sem a engine: o health ainda responde e o diagnostico
            // mostra o que houve.
            System.err.println("[bridge] falha ao inicializar a engine:");
            e.printStackTrace();
        }

        final RpcServer server = new RpcServer(Path.of(stateFile).toAbsolutePath());
        server.start();
        System.err.println("BRIDGE_READY port=" + server.port());
    }
}
