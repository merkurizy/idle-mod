package dev.idlemod.offlineprogression;

import net.minecraft.server.world.ServerWorld;

/**
 * Scoped virtual-time context for catch-up replay.
 *
 * <p>While a component tick is running, calls to {@code World#getTime()} must observe the
 * virtual tick being replayed rather than the live world time. This matters for vanilla hoppers:
 * {@code HopperBlockEntity.serverTick} stores {@code world.getTime()} into {@code lastTickTime}
 * and {@code transfer} compares the source and destination hoppers' {@code lastTickTime} to
 * decide whether the destination hopper already ticked this tick (cooldown 7 vs 8).
 *
 * <p>The context is scoped to the server thread and to one world instance. Outside replay it is
 * inactive and {@code World#getTime()} behaves normally.
 */
public final class ReplayContext {
	private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();

	private ReplayContext() {
	}

	private record Context(ServerWorld world, long virtualTime) {
	}

	/** Activates virtual time for {@code world}; always pair with {@link #close()}. */
	public static Scope begin(ServerWorld world, long virtualTime) {
		Context previous = CURRENT.get();
		CURRENT.set(new Context(world, virtualTime));
		return new Scope(previous);
	}

	/** Returns the virtual time for {@code world}, or {@code -1} when no replay context applies. */
	public static long virtualTime(ServerWorld world) {
		Context ctx = CURRENT.get();
		if (ctx == null || ctx.world() != world) {
			return -1L;
		}
		return ctx.virtualTime();
	}

	public static final class Scope implements AutoCloseable {
		private final Context previous;
		private boolean closed;

		private Scope(Context previous) {
			this.previous = previous;
		}

		@Override
		public void close() {
			if (closed) {
				return;
			}
			closed = true;
			if (previous == null) {
				CURRENT.remove();
			} else {
				CURRENT.set(previous);
			}
		}
	}
}
