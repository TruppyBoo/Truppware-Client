package trupp.ware.util;


/**
 * The client's typefaces. Inter, in the three weights the UI actually distinguishes: dim body,
 * active row, and header.
 *
 * <p>Each weight is its own atlas, so keep the set small — three is enough to build a clear
 * hierarchy and every extra one costs a texture. They are rasterised large and drawn scaled down,
 * which is what keeps small text crisp instead of blocky.</p>
 */
public class Fonts {

    private static final String DIR = "/assets/trupp/fonts/";

    /** Body text: module names, setting labels. */
    public static final CustomFontRenderer REGULAR = new CustomFontRenderer(DIR + "Inter-Regular.ttf", 40f);
    /** Active rows and values — one step up from body without shouting. */
    public static final CustomFontRenderer MEDIUM = new CustomFontRenderer(DIR + "Inter-Medium.ttf", 40f);
    /** Panel headers and the client name. */
    public static final CustomFontRenderer SEMIBOLD = new CustomFontRenderer(DIR + "Inter-SemiBold.ttf", 40f);

    /**
     * Legacy alias — older modules draw through this. Points at MEDIUM, not REGULAR: at the scales
     * this UI draws (roughly 8-10px on screen), Regular's stems land under a pixel and the
     * anti-aliasing washes them out, so it reads as thin rather than light.
     */
    public static final CustomFontRenderer MAIN = MEDIUM;
}
