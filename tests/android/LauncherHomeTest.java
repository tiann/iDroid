// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;

import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Home mode without a device: the decisions (LauncherHome) and the manifest that carries them.
 * The Home activity is the half that no test on a phone is needed for: it either answers Home
 * by bringing the panel forward, disabled until the setting turns it on, or Android never
 * offers iDroid as a Home app at all.
 */
public final class LauncherHomeTest {
    private static final String ANDROID = "http://schemas.android.com/apk/res/android";
    private static final String DEFAULT = "android.intent.category.DEFAULT";

    public static void main(String[] args) throws Exception {
        starts();
        setting();
        picker();
        manifest();
    }

    /** A Home start is the Home activity's filter: MAIN with HOME, and nothing else. */
    private static void starts() {
        if (!LauncherHome.isHomeStart(LauncherHome.ACTION_MAIN, true))
            throw new AssertionError("Home");
        if (LauncherHome.isHomeStart(LauncherHome.ACTION_MAIN, false))
            throw new AssertionError("the launcher's icon is not a Home start");
        if (LauncherHome.isHomeStart("android.intent.action.VIEW", true))
            throw new AssertionError("a view is not a Home start");
        if (LauncherHome.isHomeStart(null, true) || LauncherHome.isHomeStart(null, false))
            throw new AssertionError("no action");
    }

    /** The Home activity follows the setting, and is never enabled without it. */
    private static void setting() {
        if (!LauncherHome.homeEnabled(true, true))
            throw new AssertionError("the setting on enables the Home activity");
        if (LauncherHome.homeEnabled(false, true) || LauncherHome.homeEnabled(true, false)
                || LauncherHome.homeEnabled(false, false))
            throw new AssertionError("the Home activity without the setting");
    }

    /**
     * The picker is shown whenever a start withdraws the Home activity from a phone that used it as
     * Home, not only when the start itself came from Home.
     */
    private static void picker() {
        if (!LauncherHome.pickerOnStart(false, true, false))
            throw new AssertionError("a Home start with the setting off");
        if (!LauncherHome.pickerOnStart(false, false, true))
            throw new AssertionError("the Home activity withdrawn while iDroid is Home");
        if (LauncherHome.pickerOnStart(false, false, false))
            throw new AssertionError("an ordinary start with no Home to withdraw");
        if (LauncherHome.pickerOnStart(true, true, true) || LauncherHome.pickerOnStart(true, false, true))
            throw new AssertionError("the picker while the Home activity stays");
    }

    /**
     * The Home activity LauncherMode enables is the one the manifest declares: disabled as
     * installed, exported, drawing nothing, and offering only a Home filter, so that the panel
     * never becomes the activity Android keeps in its home task.
     */
    private static void manifest() throws Exception {
        Element root = document().getDocumentElement();
        String pkg = root.getAttribute("package");
        Element home = null;
        NodeList activities = root.getElementsByTagName("activity");
        for (int i = 0; i < activities.getLength(); i++) {
            Element candidate = (Element) activities.item(i);
            if (LauncherHome.HOME.equals(qualified(pkg, attribute(candidate, "name")))) home = candidate;
        }
        if (home == null)
            throw new AssertionError("AndroidManifest.xml declares no " + LauncherHome.HOME
                    + ", which LauncherMode enables");
        if (!"dev.idroid.panel.HomeActivity".equals(qualified(pkg, attribute(home, "name"))))
            throw new AssertionError("the Home component is " + attribute(home, "name")
                    + ", not the activity that brings the panel forward");
        if (!"false".equals(attribute(home, "enabled")))
            throw new AssertionError("the Home activity is enabled as installed: installing the"
                    + " app would offer a Home app without the setting");
        if (!"true".equals(attribute(home, "exported")))
            throw new AssertionError("the Home activity is not exported: Android could not start it");
        if (!"@android:style/Theme.NoDisplay".equals(attribute(home, "theme")))
            throw new AssertionError("the Home activity draws (" + attribute(home, "theme")
                    + "), and a start that only brings the panel forward has nothing to draw");
        boolean main = false, homeCategory = false, dflt = false, launcher = false;
        for (Node filter = home.getFirstChild(); filter != null; filter = filter.getNextSibling()) {
            if (!(filter instanceof Element) || !"intent-filter".equals(((Element) filter).getTagName()))
                continue;
            for (Node n = filter.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (!(n instanceof Element)) continue;
                Element e = (Element) n;
                if ("action".equals(e.getTagName()) && LauncherHome.ACTION_MAIN.equals(attribute(e, "name")))
                    main = true;
                else if ("category".equals(e.getTagName())
                        && LauncherHome.CATEGORY_HOME.equals(attribute(e, "name"))) homeCategory = true;
                else if ("category".equals(e.getTagName()) && DEFAULT.equals(attribute(e, "name")))
                    dflt = true;
                else if ("category".equals(e.getTagName())
                        && "android.intent.category.LAUNCHER".equals(attribute(e, "name"))) launcher = true;
            }
        }
        if (!main || !homeCategory || !dflt)
            throw new AssertionError("the Home activity's filter is not a Home filter: MAIN " + main
                    + ", HOME " + homeCategory + ", DEFAULT " + dflt);
        if (launcher)
            throw new AssertionError("the Home activity also answers the app's icon, so Android"
                    + " would start it as an ordinary task as well as Home");
    }

    private static org.w3c.dom.Document document() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        return factory.newDocumentBuilder().parse(manifestFile());
    }

    /** A manifest name as Android reads it: relative to the package, as .MainActivity is. */
    private static String qualified(String pkg, String name) {
        if (name.startsWith(".")) return pkg + name;
        return name.indexOf('.') < 0 ? pkg + "." + name : name;
    }

    private static String attribute(Element e, String name) {
        return e.getAttributeNS(ANDROID, name);
    }

    /** The repository's manifest, from the working directory or above it. */
    private static File manifestFile() {
        for (File dir = new File(System.getProperty("user.dir")); dir != null; dir = dir.getParentFile()) {
            File file = new File(dir, "app/AndroidManifest.xml");
            if (file.isFile()) return file;
        }
        throw new AssertionError("app/AndroidManifest.xml is not above " + System.getProperty("user.dir"));
    }
}
