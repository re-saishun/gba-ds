package id.manandemu.app;

import android.content.Context;

import java.io.File;

/**
 * Registry of emulator cores bundled inside the APK.
 * Stage 1: GBA (kyannon/gba-ds) and NDS (melonDS DS).
 * Versions/checksums are pinned in cores.lock.json at the project root.
 */
public final class CoreRegistry {

    public static final class Core {
        public final String systemId;
        public final String systemName;
        public final String coreFileName;
        public final String coreName;
        public final String coreVersion;
        public final String extensionsHint;

        Core(String systemId, String systemName, String coreFileName,
             String coreName, String coreVersion, String extensionsHint) {
            this.systemId = systemId;
            this.systemName = systemName;
            this.coreFileName = coreFileName;
            this.coreName = coreName;
            this.coreVersion = coreVersion;
            this.extensionsHint = extensionsHint;
        }

        /** Absolute path of the extracted .so inside nativeLibraryDir. */
        public String path(Context context) {
            return new File(context.getApplicationInfo().nativeLibraryDir,
                    coreFileName).getAbsolutePath();
        }

        public boolean isBundled(Context context) {
            return new File(path(context)).exists();
        }
    }

    public static final Core GBA = new Core(
            "gba", "Game Boy Advance",
            "libmain.so",
            "GBA DS native (kyannon/gba-ds)", "v1.9.6",
            ".gba / .gb / .gbc");

    public static final Core NDS = new Core(
            "nds", "Nintendo DS",
            "melondsds_libretro_android.so",
            "melonDS DS", "libretro buildbot nightly 2026-12-28",
            ".nds / .dsi");

    public static final Core[] ALL = {GBA, NDS};

    public static Core byId(String systemId) {
        for (Core core : ALL) {
            if (core.systemId.equals(systemId)) return core;
        }
        return GBA;
    }

    private CoreRegistry() {}
}
