package dev.idlemod.offlineprogression.difftest;

import dev.idlemod.offlineprogression.OfflineProgression;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Test-only entry point. Defers execution from SERVER_STARTED to the first server tick so the
 * production clock initialization performed in the same SERVER_STARTED dispatch has completed.
 * Runs the full differential + fail-closed + regression suite once and stops the server.
 */
public final class DiffTestMod implements ModInitializer {
	private boolean ran;
	private int waitTicks;

	@Override
	public void onInitialize() {
		ServerTickEvents.START_SERVER_TICK.register(server -> {
			if (ran) {
				return;
			}
			DiffTestRunner runner;
			try {
				runner = new DiffTestRunner(server);
			} catch (IllegalStateException e) {
				// Chunk tickets/level types settle during the first world tick; retry briefly.
				waitTicks++;
				if (waitTicks < 40) {
					OfflineProgression.LOGGER.info("DIFFTEST waiting for chunks to become tickable ({}): {}",
							waitTicks, e.getMessage());
					return;
				}
				ran = true;
				OfflineProgression.LOGGER.error("DIFFTEST harness could not start", e);
				writeCrashReport(e);
				server.stop(false);
				return;
			}
			ran = true;
			try {
				boolean ok = runner.executeAll();
				runner.writeReport();
				OfflineProgression.LOGGER.info("DIFFTEST finished: passed={} failed={} ok={}",
						runner.passedCount(), runner.failedCount(), ok);
			} catch (Throwable t) {
				OfflineProgression.LOGGER.error("DIFFTEST harness crashed", t);
				writeCrashReport(t);
			} finally {
				try {
					OfflineProgression.CATCHUP.clear();
					OfflineProgression.LEDGER.clear();
				} catch (Throwable ignored) {
					// best effort
				}
				server.stop(false);
			}
		});
	}

	private static void writeCrashReport(Throwable t) {
		try {
			Path out = FabricLoader.getInstance().getGameDir().resolve("difftest-report.txt");
			StringWriter sw = new StringWriter();
			t.printStackTrace(new PrintWriter(sw));
			Files.writeString(out, "DIFFTEST HARNESS CRASH\n" + sw);
		} catch (Throwable ignored) {
			// best effort
		}
	}
}
