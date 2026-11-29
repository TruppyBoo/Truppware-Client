package trupp.ware.command.commands;

import trupp.ware.command.Command;
import trupp.ware.util.aim.AimModel;
import trupp.ware.util.aim.AimNet;

import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * {@code .aim stats | train | clear | reset [bridge]} — look after the neural aim's recordings and
 * model. Plain is the fight aim (Aura); with {@code bridge}, the bridging aim (Scaffold).
 */
public class AimCommand extends Command {

    public AimCommand() {
        super("aim");
    }

    @Override
    public void execute(String[] args) {
        boolean bridge = isArg(args, 0, "bridge") || isArg(args, 1, "bridge");
        AimModel m = bridge ? AimModel.BRIDGE : AimModel.COMBAT;
        // ".aim bridge" alone, or ".aim bridge train": the action is whichever word isn't "bridge".
        String action = args.length == 0 ? "stats" : isArg(args, 0, "bridge") ? (args.length > 1 ? args[1] : "stats") : args[0];
        String user = bridge ? "Scaffold" : "Aura";

        if (action.equalsIgnoreCase("train")) {
            m.trainAsync();
        } else if (action.equalsIgnoreCase("clear")) {
            AimModel.say(m.clear() ? m.name + " recordings deleted." : "couldn't delete the " + m.name + " recordings.");
        } else if (action.equalsIgnoreCase("reset")) {
            AimModel.say(m.reset() ? "trained " + m.name + " deleted — " + user + " Neural falls back to "
                    + (bridge ? "the fight aim." : "Human.") : "couldn't delete the trained " + m.name + ".");
        } else if (action.equalsIgnoreCase("stats")) {
            long n = m.count();
            AimModel.say(n + " ticks of " + m.name + " recorded (" + (n / 20 / 60) + " min " + (n / 20 % 60) + " s).");
            AimNet net = m.get();
            if (m.training()) {
                AimModel.say("training right now.");
            } else if (net == null) {
                AimModel.say("no trained " + m.name + " yet — record with AimRecorder"
                        + (bridge ? " in Bridge mode, then .aim train bridge." : ", then .aim train."));
            } else {
                AimModel.say(String.format("trained %s on %d ticks: %.2f° off per tick (just repeating your last move: %.2f°).",
                        new SimpleDateFormat("MMM d HH:mm").format(new Date(net.trainedAt)), net.samples, net.valError, net.naiveError));
            }
        } else {
            AimModel.say(".aim stats | train | clear | reset — add 'bridge' for Scaffold's aim");
        }
    }
}
