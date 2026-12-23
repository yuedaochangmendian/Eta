package io.github.mangi.eta.hook.navigation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Saved user rules. A lower list index wins when multiple markers are visible. */
public record NavigationInsetRules(Map<String, Profile> apps) {
    public static final String KEY = "bottom_inset_rules";
    public static final int SYSTEM = -1;
    public static final int INHERIT = -2;
    private static final int MAX_APPS = 80;
    private static final int MAX_MARKERS = 24;
    private static final int MAX_ACTIVITIES = 64;
    private static final int MAX_BYTES = 36_000;
    private static final Pattern PACKAGE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)+");
    private static final Pattern ACTIVITY = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*)+");
    private static final Pattern MARKER = Pattern.compile("[A-Za-z0-9_.$-]+(?::id/[A-Za-z0-9_.$-]+)?");
    private static final Pattern STRUCTURE = Pattern.compile("layout:[a-f0-9]{32}");
    private static final NavigationInsetRules EMPTY = new NavigationInsetRules(Map.of());

    public record Rule(String id, int dp) {}
    public record Profile(int dp, List<Rule> rules, Map<String, Integer> activities,
                          boolean defaultFooterFill, Map<String, Boolean> footerOverrides) {
        public Profile(int dp, List<Rule> rules) { this(dp, rules, Map.of()); }
        public Profile(int dp, List<Rule> rules, Map<String, Integer> activities) {
            this(dp, rules, activities, false, Map.of());
        }
        public Profile {
            rules = List.copyOf(rules);
            activities = Collections.unmodifiableMap(new LinkedHashMap<>(activities));
            footerOverrides = Collections.unmodifiableMap(new LinkedHashMap<>(footerOverrides));
        }
        public String match(Set<String> visible) {
            for (Rule rule : rules) if (visible.contains(rule.id())) return rule.id();
            return null;
        }
        public Profile withDefault(int value) {
            return new Profile(value, rules, activities, defaultFooterFill, footerOverrides);
        }
        public Profile withRules(List<Rule> next) {
            return new Profile(dp, next, activities, defaultFooterFill, footerOverrides);
        }
        public Profile withDefaultFooterFill(boolean enabled) {
            return new Profile(dp, rules, activities, enabled, footerOverrides);
        }
        public Set<String> activityNames() {
            var names = new LinkedHashSet<>(activities.keySet());
            names.addAll(footerOverrides.keySet());
            return names;
        }
        public Profile withActivity(String activity, Integer value) {
            return withActivity(activity, value, value == null ? null : footerOverrides.get(activity));
        }
        public Profile withActivity(String activity, Integer value, Boolean fillOverride) {
            var next = new LinkedHashMap<>(activities);
            if (value == null || value == INHERIT) next.remove(activity);
            else next.put(activity, value);
            var fills = new LinkedHashMap<>(footerOverrides);
            if (fillOverride == null) fills.remove(activity); else fills.put(activity, fillOverride);
            return new Profile(dp, rules, next, defaultFooterFill, fills);
        }
    }

    public NavigationInsetRules { apps = Collections.unmodifiableMap(new LinkedHashMap<>(apps)); }
    public static boolean validPackage(String pkg) {
        return pkg != null && pkg.length() <= 200 && PACKAGE.matcher(pkg).matches();
    }
    public static boolean validActivity(String name) {
        return name != null && name.length() <= 240 && ACTIVITY.matcher(name).matches();
    }
    public static boolean validMarker(String id) {
        return validResourceId(id) || isStructureMarker(id);
    }
    static boolean validResourceId(String id) {
        return id != null && id.length() <= 180 && MARKER.matcher(id).matches();
    }
    public static boolean isStructureMarker(String id) {
        return id != null && id.length() == 39 && STRUCTURE.matcher(id).matches();
    }
    public static String markerLabel(String id) {
        if (isStructureMarker(id)) return "控件结构 · " + id.substring(7, 13);
        int separator = id.indexOf(":id/");
        return separator < 0 ? id : id.substring(separator + 4);
    }

    public int resolve(String pkg, String marker, int global) {
        return resolve(pkg, null, marker, global);
    }

    boolean usesWindowInsets() { return !apps.isEmpty(); }

    boolean hasFooterFills() {
        return apps.values().stream().anyMatch(profile ->
                profile.defaultFooterFill() || profile.footerOverrides().containsValue(Boolean.TRUE));
    }

    boolean fillsFooter(android.content.ComponentName component) {
        Profile profile = component == null ? null : apps.get(component.getPackageName());
        return profile != null && profile.footerOverrides().getOrDefault(component.getClassName(), profile.defaultFooterFill());
    }

    public int resolve(String pkg, android.content.ComponentName activity, String marker, int global) {
        Profile profile = pkg == null ? null : apps.get(pkg);
        if (profile == null) return global;
        if (marker != null) {
            for (Rule rule : profile.rules()) if (marker.equals(rule.id())) return rule.dp();
        }
        if (activity != null && pkg.equals(activity.getPackageName())) {
            Integer value = profile.activities().get(activity.getClassName());
            if (value != null) return value;
        }
        return profile.dp() == INHERIT ? global : profile.dp();
    }

    public NavigationInsetRules replace(String pkg, Profile profile) {
        var updated = new LinkedHashMap<>(apps);
        if (profile == null || profile.dp() == INHERIT && profile.rules().isEmpty()
                && profile.activities().isEmpty() && !profile.defaultFooterFill()
                && profile.footerOverrides().isEmpty()) updated.remove(pkg);
        else updated.put(pkg, profile);
        return new NavigationInsetRules(updated);
    }

    public static NavigationInsetRules from(Object value) {
        var parsed = value instanceof String text ? parse(text) : null;
        return parsed == null ? EMPTY : parsed;
    }

    public static NavigationInsetRules parse(String text) {
        if (text == null || text.length() > MAX_BYTES) return null;
        try {
            var root = new JSONObject(text);
            if (root.length() > MAX_APPS) return null;
            var profiles = new LinkedHashMap<String, Profile>();
            for (var keys = root.keys(); keys.hasNext(); ) {
                String pkg = keys.next();
                if (!validPackage(pkg)) return null;
                JSONObject app = root.getJSONObject(pkg);
                Object size = app.get("dp");
                if (!(size instanceof Integer dp) || !validDp(dp, INHERIT)) return null;
                JSONArray items = app.getJSONArray("markers");
                if (items.length() > MAX_MARKERS) return null;
                var rules = new ArrayList<Rule>();
                var used = new java.util.HashSet<String>();
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.getJSONObject(i);
                    Object id = item.get("id"), value = item.get("dp");
                    if (!(id instanceof String marker) || !validMarker(marker) || !used.add(marker)
                            || !(value instanceof Integer inset) || !validDp(inset, SYSTEM)) return null;
                    rules.add(new Rule(marker, inset));
                }
                var activities = new LinkedHashMap<String, Integer>();
                if (app.has("activities")) {
                    JSONObject values = app.getJSONObject("activities");
                    if (values.length() > MAX_ACTIVITIES) return null;
                    for (var names = values.keys(); names.hasNext(); ) {
                        String activity = names.next();
                        if (!validActivity(activity) || !(values.get(activity) instanceof Integer inset)
                                || !validDp(inset, SYSTEM)) return null;
                        activities.put(activity, inset);
                    }
                }
                Object defaultFill = app.has("defaultFooterFill") ? app.get("defaultFooterFill") : Boolean.FALSE;
                if (!(defaultFill instanceof Boolean enabled)) return null;
                var fills = new LinkedHashMap<String, Boolean>();
                if (!readFooterOverrides(app, "footerFills", true, fills)
                        || !readFooterOverrides(app, "footerFillExclusions", false, fills)) return null;
                var profile = new Profile(dp, rules, activities, enabled, fills);
                if (profile.activityNames().size() > MAX_ACTIVITIES) return null;
                profiles.put(pkg, profile);
            }
            return new NavigationInsetRules(profiles);
        } catch (JSONException invalid) { return null; }
    }

    private static boolean readFooterOverrides(JSONObject app, String key, boolean enabled,
                                               Map<String, Boolean> overrides) throws JSONException {
        if (!app.has(key)) return true;
        JSONArray names = app.getJSONArray(key);
        if (names.length() > MAX_ACTIVITIES) return false;
        for (int i = 0; i < names.length(); i++) {
            if (!(names.get(i) instanceof String activity) || !validActivity(activity)
                    || overrides.putIfAbsent(activity, enabled) != null) return false;
        }
        return true;
    }

    public String encode() {
        try {
            var root = new JSONObject();
            for (var entry : apps.entrySet()) {
                var items = new JSONArray();
                for (Rule rule : entry.getValue().rules())
                    items.put(new JSONObject().put("id", rule.id()).put("dp", rule.dp()));
                var profile = new JSONObject().put("dp", entry.getValue().dp()).put("markers", items);
                if (!entry.getValue().activities().isEmpty())
                    profile.put("activities", new JSONObject(entry.getValue().activities()));
                if (entry.getValue().defaultFooterFill()) profile.put("defaultFooterFill", true);
                var enabled = new JSONArray();
                var disabled = new JSONArray();
                entry.getValue().footerOverrides().forEach((name, value) -> (value ? enabled : disabled).put(name));
                if (enabled.length() > 0) profile.put("footerFills", enabled);
                if (disabled.length() > 0) profile.put("footerFillExclusions", disabled);
                root.put(entry.getKey(), profile);
            }
            return root.toString();
        } catch (JSONException invalid) { throw new IllegalArgumentException(invalid); }
    }

    private static boolean validDp(int dp, int minimum) { return dp >= minimum && dp <= NavigationBottomInset.MAX_DP; }
}
