package trupp.ware.util.aim;

import com.google.gson.Gson;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.util.List;

/**
 * Where a trained aim lives: loaded from disk the first time it's asked for, replaced in one go when
 * a training run finishes. Training runs on its own thread so the game never stalls.
 *
 * <p>Two of them, each with its own recordings and its own network, because they're two different
 * hands: {@link #COMBAT} chases a player round your screen (AimRecorder Trainer / Live, used by Aura),
 * {@link #BRIDGE} swings down onto a block face beside your feet and holds there (AimRecorder Bridge,
 * used by Scaffold). One taught on the other's job misses.</p>
 */
public final class AimModel {

    /** Fights. The original file names, so recordings and models from before carry on. */
    public static final AimModel COMBAT = new AimModel("aim", "samples.bin", "model.json",
            "AimRecorder (Trainer or Live)", "Set Aura RotMode to Neural.");
    /** Bridging. */
    public static final AimModel BRIDGE = new AimModel("bridge aim", "bridge-samples.bin", "bridge-model.json",
            "AimRecorder Bridge", "Set Scaffold RotMode to Neural.");

    /** Below this there isn't enough of you to learn from (about a minute of aiming). */
    public static final int MIN_SAMPLES = 1200;

    /** How it's named in chat, and what to tell you to do with it. */
    public final String name;
    private final String samplesName, modelName, recordWith, useWith;

    private volatile AimNet model;
    private volatile boolean loaded;
    private volatile boolean training;

    private AimModel(String name, String samplesName, String modelName, String recordWith, String useWith) {
        this.name = name;
        this.samplesName = samplesName;
        this.modelName = modelName;
        this.recordWith = recordWith;
        this.useWith = useWith;
    }

    public File file() {
        return new File(AimData.dir(), modelName);
    }

    public File samplesFile() {
        return new File(AimData.dir(), samplesName);
    }

    // ---- the recordings ----

    public void append(List<float[]> samples) throws IOException {
        AimData.append(samplesFile(), samples);
    }

    /** Ticks recorded so far. */
    public long count() {
        return AimData.count(samplesFile());
    }

    /** Delete the recordings. */
    public boolean clear() {
        return AimData.clear(samplesFile());
    }

    // ---- the trained network ----

    /** The trained aim, or null if there isn't one yet. */
    public AimNet get() {
        if (!loaded) load();
        return model;
    }

    public boolean training() {
        return training;
    }

    private synchronized void load() {
        if (loaded) return;
        loaded = true;
        File f = file();
        if (!f.exists()) return;
        try (Reader r = new FileReader(f)) {
            AimNet n = new Gson().fromJson(r, AimNet.class);
            if (n != null && n.valid()) model = n;
        } catch (Exception e) {
            model = null;
        }
    }

    /** Delete the trained aim. */
    public synchronized boolean reset() {
        model = null;
        loaded = true;
        File f = file();
        return !f.exists() || f.delete();
    }

    /** Train on everything recorded so far, in the background. Messages go to chat. */
    public synchronized void trainAsync() {
        if (training) {
            say(name + " is already training — hang on");
            return;
        }
        training = true;
        Thread t = new Thread(() -> {
            try {
                List<float[]> data = AimData.load(samplesFile());
                if (data.size() < MIN_SAMPLES) {
                    say("only " + data.size() + " ticks of " + name + " recorded — need " + MIN_SAMPLES
                            + " (about a minute). Record some more with " + recordWith + ".");
                    return;
                }
                say("training " + name + " on " + data.size() + " ticks...");
                AimNet n = AimNet.train(data, AimModel::say);
                try (Writer w = new FileWriter(file())) {
                    new Gson().toJson(n, w);
                }
                model = n;
                loaded = true;
                say(String.format("%s done. Your next move, guessed: %.2f° off per tick on average "
                        + "(just repeating your last move: %.2f°). %s", name, n.valError, n.naiveError, useWith));
            } catch (Throwable e) {
                say(name + " training failed: " + e);
            } finally {
                training = false;
            }
        }, "TruppWare-AimTrain");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    /** Chat line, from any thread. */
    public static void say(String msg) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.gui != null) mc.gui.getChat().addMessage(Component.literal("§b[NeuralAim]§r " + msg));
        });
    }
}
