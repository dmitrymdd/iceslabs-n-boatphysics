package io.github.dmitrymdd.iceslabs.test;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.entity.Entity;
import net.minecraft.entity.MovementType;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.vehicle.AbstractBoatEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.Vec3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Dev-only check of the server side of a player-driven boat.
 * <p>
 * Every boat tagged "replay_dz&lt;N&gt;" is simulated by the server as usual (like a client would).
 * Each tick its new position is fed to a ghost boat on an identical lane N blocks away in z, the same
 * way ServerPlayNetworkHandler.onVehicleMove does it: move(PLAYER, target - lastGood), then
 * compare horizontally. More than 0.25 blocks off is what the server logs as "moved wrongly" and
 * snaps the boat back for.
 */
public class ReplayTest implements ModInitializer {

	public static final Set<Object> GHOSTS = Collections.newSetFromMap(new IdentityHashMap<>());

	private static final Logger LOGGER = LoggerFactory.getLogger("iceslabs-test");
	private static final Map<UUID, Replay> REPLAYS = new LinkedHashMap<>();

	private static final class Replay {
		final String name;
		final Entity ghost;
		final double dz;
		double lastX;
		double lastY;
		double lastZ;
		int steps;
		int fails;
		double maxDist;

		Replay(String name, Entity ghost, double dz) {
			this.name = name;
			this.ghost = ghost;
			this.dz = dz;
		}
	}

	@Override
	public void onInitialize() {
		ServerTickEvents.END_SERVER_TICK.register(ReplayTest::tick);
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> REPLAYS.values().forEach(r ->
				LOGGER.info("REPLAY_SUMMARY {} steps={} fails={} maxDist={}", r.name, r.steps, r.fails, String.format("%.3f", r.maxDist))));
	}

	private static void tick(MinecraftServer server) {
		ServerWorld level = server.getOverworld();
		for (Entity entity : level.iterateEntities()) {
			if (!(entity instanceof AbstractBoatEntity source)) {
				continue;
			}
			String tag = source.getCommandTags().stream().filter(t -> t.startsWith("replay_dz")).findFirst().orElse(null);
			if (tag == null) {
				continue;
			}

			Replay replay = REPLAYS.get(source.getUuid());
			if (replay == null) {
				Entity ghost = source.getType().create(level, SpawnReason.COMMAND);
				GHOSTS.add(ghost);
				replay = new Replay(String.join(",", source.getCommandTags()), ghost, Double.parseDouble(tag.substring("replay_dz".length())));
				ghost.updatePositionAndAngles(source.getX(), source.getY(), source.getZ() + replay.dz, source.getYaw(), 0.0f);
				ghost.setOnGround(true);
				replay.lastX = ghost.getX();
				replay.lastY = ghost.getY();
				replay.lastZ = ghost.getZ();
				REPLAYS.put(source.getUuid(), replay);
				continue;
			}

			Entity ghost = replay.ghost;
			double targetX = source.getX();
			double targetY = source.getY();
			double targetZ = source.getZ() + replay.dz;
			double oldX = ghost.getX();
			double oldY = ghost.getY();
			double oldZ = ghost.getZ();

			ghost.move(MovementType.PLAYER, new Vec3d(targetX - replay.lastX, targetY - replay.lastY, targetZ - replay.lastZ));
			double dx = targetX - ghost.getX();
			double dz = targetZ - ghost.getZ();
			double dist = Math.sqrt(dx * dx + dz * dz); // vanilla ignores y here
			replay.steps++;
			if (dist * dist > 0.0625) {
				replay.fails++;
				replay.maxDist = Math.max(replay.maxDist, dist);
				LOGGER.warn("REPLAY_FAIL {} step={} dist={} at {} {} {}", replay.name, replay.steps, String.format("%.3f", dist),
						String.format("%.2f", targetX), String.format("%.2f", targetY), String.format("%.2f", targetZ));
				ghost.updatePositionAndAngles(oldX, oldY, oldZ, ghost.getYaw(), ghost.getPitch());
			} else {
				ghost.updatePositionAndAngles(targetX, targetY, targetZ, ghost.getYaw(), ghost.getPitch());
				ghost.setMovement(source.isOnGround(), new Vec3d(targetX - oldX, targetY - oldY, targetZ - oldZ));
				replay.lastX = targetX;
				replay.lastY = targetY;
				replay.lastZ = targetZ;
			}
		}
	}
}
