package trupp.ware.truppware.module.settings;

import java.util.List;

public class ModeSetting extends Setting{


    public List<String> modes;
    public String currentMode;
    public int index;

    public ModeSetting(String name, List<String> modes) {
        super(name);
        this.modes = modes;
        this.index = 0;
        this.currentMode = modes.get(0);
    }


    public void cycle(){
        index++;
        if(index >= modes.size()){
            index = 0;
        }
        currentMode = modes.get(index);
    }

    /**
     * Select a mode by name. Keeps {@code index} in step with it, which matters because that is what
     * the config writes out — setting currentMode alone would save the wrong mode back.
     */
    public void setMode(String mode) {
        int i = modes.indexOf(mode);
        if (i < 0) return;
        index = i;
        currentMode = modes.get(i);
    }

    public String getCurrentMode() {
        return currentMode;
    }

    public List<String> getModes() {
        return modes;
    }

    public void setModes(List<String> modes) {
        this.modes = modes;
    }

}
