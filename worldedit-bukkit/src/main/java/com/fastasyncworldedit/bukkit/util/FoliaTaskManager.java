package com.fastasyncworldedit.bukkit.util;

import com.fastasyncworldedit.core.util.FoliaSupport;
import com.fastasyncworldedit.core.util.TaskManager;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.world.World;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;

import javax.annotation.Nonnull;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * {@link TaskManager} implementation for Folia. Folia removes Bukkit's single-threaded scheduler
 * ({@code BukkitTaskManager}'s {@code plugin.getServer().getScheduler()} calls throw
 * {@code UnsupportedOperationException: Unsupported in region threading} there), so every scheduling primitive here is
 * routed through Folia's region/global/async schedulers instead.
 *
 * <p>The base {@link TaskManager} API predates per-location scheduling and carries no location context on
 * {@code task}/{@code later}/{@code repeat}, so those are dispatched on the global region thread. Call sites that need a
 * specific chunk's owning region thread use {@link #syncAt(Supplier, World, int, int)} instead (see
 * {@code FoliaThirdPartyExtent}).</p>
 */
public class FoliaTaskManager extends TaskManager {

    private final Plugin plugin;
    private final AtomicInteger idCounter = new AtomicInteger();
    private final Map<Integer, ScheduledTask> taskMap = new ConcurrentHashMap<>();

    public FoliaTaskManager(final Plugin plugin) {
        this.plugin = plugin;
    }

    private static <R> Consumer<R> asConsumer(Runnable runnable) {
        return ignored -> runnable.run();
    }

    private static long ticksToMs(int ticks) {
        return ticks * 50L;
    }

    @Override
    public int repeat(@Nonnull final Runnable runnable, final int interval) {
        ScheduledTask task = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, asConsumer(runnable), 1, interval);
        int id = idCounter.getAndIncrement();
        taskMap.put(id, task);
        return id;
    }

    @Override
    public int repeatAsync(@Nonnull final Runnable runnable, final int interval) {
        ScheduledTask task = Bukkit.getAsyncScheduler().runAtFixedRate(
                plugin,
                asConsumer(runnable),
                0,
                ticksToMs(interval),
                TimeUnit.MILLISECONDS
        );
        int id = idCounter.getAndIncrement();
        taskMap.put(id, task);
        return id;
    }

    @Override
    public void async(@Nonnull final Runnable runnable) {
        Bukkit.getAsyncScheduler().runNow(plugin, asConsumer(runnable));
    }

    @Override
    public void task(@Nonnull final Runnable runnable) {
        Bukkit.getGlobalRegionScheduler().run(plugin, asConsumer(runnable));
    }

    @Override
    public void later(@Nonnull final Runnable runnable, final int delay) {
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, asConsumer(runnable), Math.max(1, delay));
    }

    @Override
    public void laterAsync(@Nonnull final Runnable runnable, final int delay) {
        Bukkit.getAsyncScheduler().runDelayed(plugin, asConsumer(runnable), ticksToMs(delay), TimeUnit.MILLISECONDS);
    }

    @Override
    public void cancel(final int task) {
        ScheduledTask scheduledTask = taskMap.remove(task);
        if (scheduledTask != null) {
            scheduledTask.cancel();
        }
    }

    // FAWE-Folia start - run the supplier on the region thread that owns (world, chunkX, chunkZ), waiting for the result.
    // Runs inline when already on that region thread to avoid a pointless round-trip (and to avoid ever blocking a region
    // thread on itself).
    @Override
    public <T> T syncAt(final Supplier<T> supplier, final World world, final int chunkX, final int chunkZ) {
        final org.bukkit.World adapted = BukkitAdapter.adapt(world);
        if (Bukkit.isOwnedByCurrentRegion(adapted, chunkX, chunkZ)) {
            return supplier.get();
        }
        if (FoliaSupport.isTickThread()) {
            // On some other region's tick thread: scheduling onto the target region and blocking here would dead-lock if
            // the target region is itself waiting on this one. This should not happen for the current call sites (which
            // only call syncAt from FAWE's async pool), but fail loudly instead of risking a watchdog kill.
            throw new IllegalStateException("syncAt called from a foreign region tick thread");
        }
        final FutureTask<T> task = new FutureTask<>(supplier::get);
        Bukkit.getRegionScheduler().run(plugin, adapted, chunkX, chunkZ, asConsumer(task));
        try {
            return task.get();
        } catch (InterruptedException | ExecutionException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void taskAt(@Nonnull final Runnable runnable, final World world, final int chunkX, final int chunkZ) {
        Bukkit.getRegionScheduler().run(plugin, BukkitAdapter.adapt(world), chunkX, chunkZ, asConsumer(runnable));
    }

    /**
     * Run the supplier on the region thread that owns {@code context}'s entity, waiting for the result. Not part of the
     * {@link TaskManager} contract (entities are a Bukkit/adapter-layer concept); callers on Folia-specific code paths cast
     * to {@code FoliaTaskManager} to reach this.
     */
    public <T> T syncWith(final Supplier<T> supplier, final Entity context) {
        if (Bukkit.isOwnedByCurrentRegion(context)) {
            return supplier.get();
        }
        final FutureTask<T> task = new FutureTask<>(supplier::get);
        context.getScheduler().execute(plugin, task, null, 0);
        try {
            return task.get();
        } catch (InterruptedException | ExecutionException e) {
            throw new RuntimeException(e);
        }
    }
    // FAWE-Folia end

}
