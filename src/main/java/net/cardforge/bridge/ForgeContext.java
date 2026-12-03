package net.cardforge.bridge;

import forge.StaticData;
import forge.card.CardDb;
import forge.gui.GuiBase;
import forge.model.FModel;

/**
 * Carrega a engine uma vez e mantém o JVM quente.
 *
 * <p>A inicialização espelha o que a CLI {@code sim} do Forge faz
 * ({@code forge/view/Main.java} + {@code forge/view/SimulateMatch.java}):
 * instalar a interface de GUI e depois {@code FModel.initialize(null, null)}.
 *
 * <p>Detalhe importante: {@code ForgeConstants.RES_DIR} sai de
 * {@code GuiDesktop.getAssetsDir()}, que em build de release devolve string vazia —
 * ou seja, {@code res/} (os 34k scripts de carta) é procurado <em>relativo ao diretório
 * de trabalho do processo</em>. Por isso o bridge precisa ser iniciado com o diretório
 * de instalação do Forge como working directory.
 */
public final class ForgeContext {

    private static volatile boolean initialized;
    private static volatile long bootMillis;

    private ForgeContext() {
    }

    /** Inicializa a engine (idempotente). */
    public static synchronized void init() {
        if (initialized) {
            return;
        }
        final long start = System.currentTimeMillis();
        GuiBase.setInterface(new forge.GuiDesktop());
        FModel.initialize(null, null);
        bootMillis = System.currentTimeMillis() - start;
        initialized = true;
    }

    public static boolean isInitialized() {
        return initialized;
    }

    public static long bootMillis() {
        return bootMillis;
    }

    /** O banco de cartas comum da engine. */
    public static CardDb db() {
        init();
        return StaticData.instance().getCommonCards();
    }

    /** Total de cartas carregadas no banco. */
    public static int cardCount() {
        init();
        return StaticData.instance().getCommonCards().getAllCards().size();
    }
}
