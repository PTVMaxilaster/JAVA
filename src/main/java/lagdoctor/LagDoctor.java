package lagdoctor;

import java.io.IOException;
import java.io.PrintWriter;
import java.lang.management.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;

/** Detecta fotogramas lentos y anota qué estaba pasando en ese momento. */
public class LagDoctor implements ClientModInitializer {
    private static final double SPIKE_MS = 33; // por debajo de 30 FPS o el doble de lo normal
    private static final double MIN_MS = 20;

    private record Sample(StackTraceElement[] stack) {}
    private record Spike(double ms, long gcMs, int chunks, int newChunks, int entities,
                         String topEntities, List<Sample> samples, double sinceJoin) {}

    private final Queue<Sample> samples = new ConcurrentLinkedQueue<>();
    private final BlockingQueue<Spike> spikes = new LinkedBlockingQueue<>(500);
    private final Map<String, Integer> causes = new TreeMap<>();
    private final Map<String, Integer> suspects = new HashMap<>();

    private volatile Thread renderThread;
    private volatile long lastFrame;
    private long lastGc, joinedAt;
    private int lastChunks;
    private double average = 10;

    @Override
    public void onInitializeClient() {
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("lagdoctor", "probe"), graphics -> frame());
        daemon("LagDoctor-muestreo", this::sampleLoop);
        daemon("LagDoctor-informe", this::writeLoop);
    }

    private static void daemon(String name, Runnable task) {
        Thread t = new Thread(task, name);
        t.setDaemon(true);
        t.setContextClassLoader(LagDoctor.class.getClassLoader());
        t.start();
    }

    /** Se llama una vez por fotograma, en el hilo de renderizado. */
    private void frame() {
        Minecraft mc = Minecraft.getInstance();
        long now = System.nanoTime();
        long gc = gcMillis();
        renderThread = Thread.currentThread();
        if (mc.level == null || !mc.isWindowActive()) { lastFrame = 0; samples.clear(); return; }

        int chunks = mc.level.getChunkSource().getLoadedChunksCount();
        double ms = lastFrame == 0 ? 0 : (now - lastFrame) / 1e6;
        if (ms == 0 || ms > 15000) {
            joinedAt = now;
        } else if (ms > SPIKE_MS || (ms > MIN_MS && ms > average * 2)) {
            Map<String, Integer> types = new HashMap<>();
            for (Entity e : mc.level.entitiesForRendering()) types.merge(e.getType().toString(), 1, Integer::sum);
            spikes.offer(new Spike(ms, gc - lastGc, chunks, chunks - lastChunks, mc.level.getEntityCount(),
                    top(types, 3), new ArrayList<>(samples), (now - joinedAt) / 1e9));
        } else {
            average = average * 0.98 + ms * 0.02;
        }
        samples.clear();
        lastGc = gc;
        lastChunks = chunks;
        lastFrame = now;
    }

    private static long gcMillis() {
        long total = 0;
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
            String n = b.getName();
            if (!n.contains("Cycles") && !n.contains("Concurrent")) total += Math.max(0, b.getCollectionTime());
        }
        return total;
    }

    private void sampleLoop() {
        while (true) {
            Thread t = renderThread;
            long last = lastFrame;
            if (t != null && last != 0 && System.nanoTime() - last > 20_000_000L && samples.size() < 200) {
                samples.add(new Sample(t.getStackTrace()));
            }
            try { Thread.sleep(8); } catch (InterruptedException e) { return; }
        }
    }

    private void writeLoop() {
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path file = FabricLoader.getInstance().getGameDir().resolve("logs/lagdoctor-" + stamp + ".txt");
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        Map<Long, Long> previous = new HashMap<>();
        String cpu = "";
        long snapshotAt = System.nanoTime();
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(file, StandardCharsets.UTF_8))) {
            out.println("LagDoctor 0.1 | núcleos: " + Runtime.getRuntime().availableProcessors()
                    + " | memoria máx. MB: " + Runtime.getRuntime().maxMemory() / 1048576);
            out.println("Mods: " + FabricLoader.getInstance().getAllMods().size());
            out.flush();
            int count = 0;
            while (true) {
                Spike s = spikes.poll(500, TimeUnit.MILLISECONDS);
                // Uso de CPU por grupo de hilos en la última ventana
                long now = System.nanoTime();
                if (now - snapshotAt >= 500_000_000L) {
                    Map<String, Integer> use = new HashMap<>();
                    for (long id : threads.getAllThreadIds()) {
                        ThreadInfo info = threads.getThreadInfo(id);
                        long time = threads.getThreadCpuTime(id);
                        if (info == null || time < 0) continue;
                        Long before = previous.put(id, time);
                        if (before != null) {
                            String group = info.getThreadName().replaceAll("[-# ]*\\d+$", "");
                            use.merge(group, (int) ((time - before) * 100 / (now - snapshotAt)), Integer::sum);
                        }
                    }
                    cpu = top(use, 4);
                    snapshotAt = now;
                }
                if (s == null) continue;
                String cause = classify(s);
                Map<String, Integer> mods = new HashMap<>();
                Map<String, Integer> methods = new HashMap<>();
                for (Sample sample : s.samples()) {
                    if (sample.stack().length == 0) continue;
                    methods.merge(sample.stack()[0].getClassName() + "." + sample.stack()[0].getMethodName(), 1, Integer::sum);
                    String mod = suspect(sample.stack());
                    if (mod != null) mods.merge(mod, 1, Integer::sum);
                }
                causes.merge(cause, 1, Integer::sum);
                mods.forEach((k, v) -> suspects.merge(k, v, Integer::sum));
                out.printf("%n[t=%.0fs] %.0f ms | %s | GC %d ms | chunks %d (%+d) | entidades %d%n",
                        s.sinceJoin(), s.ms(), cause, s.gcMs(), s.chunks(), s.newChunks(), s.entities());
                out.println("  CPU % por hilo (100 = un núcleo): " + cpu);
                out.println("  Entidades: " + s.topEntities());
                out.println("  Código: " + top(methods, 3));
                out.println("  Mods en la pila: " + top(mods, 3));
                if (++count % 10 == 0) {
                    out.println("\n=== RESUMEN (" + count + " bajones) ===");
                    out.println("Causas: " + top(causes, 6));
                    out.println("Sospechosos: " + top(suspects, 8));
                }
                out.flush();
            }
        } catch (IOException | InterruptedException e) {
            System.err.println("[LagDoctor] " + e);
        }
    }

    private static String classify(Spike s) {
        if (s.gcMs() > s.ms() * 0.4) return "MEMORIA (GC)";
        if (s.samples().isEmpty()) return "SIN MUESTRA";
        int waiting = 0, chunk = 0, entity = 0, driver = 0;
        for (Sample sample : s.samples()) {
            StackTraceElement[] st = sample.stack();
            if (st.length == 0) continue;
            String head = st[0].getMethodName();
            String all = Arrays.stream(st).map(f -> f.getClassName() + f.getMethodName())
                    .collect(Collectors.joining()).toLowerCase(Locale.ROOT);
            if (head.equals("park") || head.equals("sleep") || head.startsWith("wait")) waiting++;
            else if (st[0].getClassName().startsWith("org.lwjgl")) driver++;
            else if (all.contains("chunk")) chunk++;
            else if (all.contains("entity")) entity++;
        }
        int half = s.samples().size() / 2;
        if (waiting > half) return "ESPERANDO (GPU u otro hilo)";
        if (driver > half) return "DRIVER GRÁFICO";
        if (chunk > half) return "CHUNKS";
        if (entity > half) return "ENTIDADES";
        return "OTRO";
    }

    /** Primer elemento de la pila que pertenece a un mod. */
    private static String suspect(StackTraceElement[] stack) {
        for (StackTraceElement f : stack) {
            String[] parts = f.getMethodName().split("\\$");
            if (parts.length >= 4) return "mixin:" + parts[2];
            try {
                var source = Class.forName(f.getClassName(), false, LagDoctor.class.getClassLoader())
                        .getProtectionDomain().getCodeSource();
                if (source == null) continue;
                String path = source.getLocation().getPath();
                String jar = path.substring(path.lastIndexOf('/') + 1);
                if (path.contains("/mods/") && !jar.startsWith("lagdoctor")) return jar;
            } catch (Throwable ignored) {
                // clase no visible desde este cargador
            }
        }
        return null;
    }

    private static String top(Map<String, Integer> map, int n) {
        return map.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(n).map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining(", "));
    }
}
