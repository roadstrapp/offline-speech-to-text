package dev.notune.transcribe;

import android.content.Context;
import android.media.AudioFocusRequest;
import android.media.AudioManager;

public class AudioFocusPauser {
    private AudioFocusRequest focusRequest = null;

    public boolean request(Context ctx) {
        return request(ctx, focusChange -> { });
    }

    public boolean request(Context ctx, AudioManager.OnAudioFocusChangeListener focusListener) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;

            // always release first
            abandon(ctx);

            focusRequest = new AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
            ).setOnAudioFocusChangeListener(focusListener).build();
            return am.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        } catch (Exception ignored) {
            return false;
        }
    }

    public void abandon(Context ctx) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;

            if (focusRequest != null) {
                am.abandonAudioFocusRequest(focusRequest);
            }
            focusRequest = null;
        } catch (Exception ignored) { }
    }
}
