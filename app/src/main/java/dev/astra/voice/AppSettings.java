package dev.astra.voice;

import android.content.Context;
import android.content.SharedPreferences;

/** Private app storage. No provider credential belongs on the device. */
final class AppSettings {
    private final SharedPreferences preferences;

    AppSettings(Context context) {
        preferences = context.getSharedPreferences("astra_private", Context.MODE_PRIVATE);
    }

    String url() { return preferences.getString("url", ""); }
    String token() { return preferences.getString("token", ""); }
    String playerName() { return preferences.getString("player_name", ""); }
    boolean allowHttp() { return preferences.getBoolean("allow_http", false); }
    boolean consentGiven() { return preferences.getBoolean("voice_consent", false); }
    int sizeDp() { return preferences.getInt("size_dp", 88); }
    int overlayX() { return preferences.getInt("overlay_x", 24); }
    int overlayY() { return preferences.getInt("overlay_y", 140); }
    boolean paired() { return !url().isEmpty() && !token().isEmpty(); }

    void connection(String url, boolean allowHttp) {
        SharedPreferences.Editor editor = preferences.edit();
        if (!url.equals(url()) || allowHttp != allowHttp()) {
            editor.remove("token").remove("player_name");
        }
        editor.putString("url", url).putBoolean("allow_http", allowHttp).apply();
    }

    void pairedAs(String token, String name) {
        preferences.edit().putString("token", token).putString("player_name", name).apply();
    }

    void forget() { preferences.edit().remove("token").remove("player_name").apply(); }
    void consent() { preferences.edit().putBoolean("voice_consent", true).apply(); }
    void size(int dp) { preferences.edit().putInt("size_dp", dp).apply(); }
    void position(int x, int y) {
        preferences.edit().putInt("overlay_x", x).putInt("overlay_y", y).apply();
    }
}
