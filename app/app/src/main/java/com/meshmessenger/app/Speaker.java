package com.meshmessenger.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/* loaded from: classes.dex */
public class Speaker {
    public static final int STARTED = 0;
    public static final int STOPPED = 1;
    public static final int UNAVAILABLE = 2;
    private final Callback callback;
    private final Context ctx;
    private AudioFocusRequest focusRequest;
    private float rate;
    private TextToSpeech tts;
    private final ArrayDeque<Pending> pending = new ArrayDeque<>();
    private final Set<String> queuedAutoIds = new HashSet();
    private final Set<String> queuedIds = new HashSet();
    private int generation = 0;
    private boolean initializing = false;
    private boolean ready = false;
    private boolean unavailable = false;
    private long unavailableAtMs = 0;
    private volatile String speakingId = "";

    public interface Callback {
        void onStateChanged();

        void onUnavailable();
    }

    private static class Pending {
        final boolean flush;
        final String id;
        final String text;

        Pending(String str, String str2, boolean z) {
            this.id = str;
            this.text = str2;
            this.flush = z;
        }
    }

    public Speaker(Context context, Callback callback) {
        this.rate = 1.0f;
        this.ctx = context.getApplicationContext();
        this.callback = callback;
        this.rate = this.ctx.getSharedPreferences("meshmessenger", 0).getFloat("speechRate", 1.0f);
    }

    public String speakingId() {
        return this.speakingId;
    }

    public boolean isSpeaking(String str) {
        return str != null && str.equals(this.speakingId);
    }

    public boolean isSpeakingOrQueued() {
        return (this.speakingId.isEmpty() && this.queuedIds.isEmpty() && this.pending.isEmpty()) ? false : true;
    }

    public float rate() {
        return this.rate;
    }

    public synchronized void setRate(float f) {
        this.rate = f;
        this.ctx.getSharedPreferences("meshmessenger", 0).edit().putFloat("speechRate", f).apply();
        if (this.ready && this.tts != null) {
            try {
                this.tts.setSpeechRate(this.rate);
            } catch (Exception e) {
            }
        }
    }

    public synchronized int speak(String str, String str2, boolean z) {
        if (str2 != null) {
            if (!str2.trim().isEmpty()) {
                if (z && (isSpeaking(str) || this.queuedIds.contains(str))) {
                    stopLocked();
                    return 1;
                }
                if (this.unavailable) {
                    if (!z) {
                        return 2;
                    }
                    if (System.currentTimeMillis() - this.unavailableAtMs < 30000L) {
                        return 2;
                    }
                    this.unavailable = false;
                }
                if (!z && this.queuedAutoIds.size() >= 3) {
                    return 1;
                }
                if (this.ready && this.tts != null) {
                    return doSpeak(str, str2, z) ? 0 : 2;
                }
                if (z) {
                    this.pending.clear();
                    this.queuedIds.clear();
                    this.queuedAutoIds.clear();
                } else if (this.pending.size() >= 4) {
                    return 1;
                }
                this.pending.add(new Pending(str, str2, z));
                this.queuedIds.add(str);
                if (!z) {
                    this.queuedAutoIds.add(str);
                }
                this.callback.onStateChanged();
                if (!this.initializing) {
                    initLocked();
                }
                return 0;
            }
        }
        return 1;
    }

    public synchronized void stop() {
        stopLocked();
    }

    private void stopLocked() {
        this.pending.clear();
        this.queuedIds.clear();
        this.queuedAutoIds.clear();
        if (this.tts != null) {
            try {
                this.tts.stop();
            } catch (Exception e) {
            }
        }
        this.speakingId = "";
        abandonFocus();
        this.callback.onStateChanged();
    }

    public synchronized void shutdown() {
        this.generation++;
        this.pending.clear();
        this.queuedIds.clear();
        this.queuedAutoIds.clear();
        if (this.tts != null) {
            try {
                this.tts.stop();
            } catch (Exception e) {
            }
            try {
                this.tts.shutdown();
            } catch (Exception e2) {
            }
            this.tts = null;
        }
        this.initializing = false;
        this.ready = false;
        this.unavailable = false;
        this.speakingId = "";
        abandonFocus();
    }

    private void initLocked() {
        this.initializing = true;
        final int i = this.generation;
        try {
            this.tts = new TextToSpeech(this.ctx, new TextToSpeech.OnInitListener() { // from class: com.meshmessenger.app.Speaker.1
                @Override // android.speech.tts.TextToSpeech.OnInitListener
                public void onInit(int i2) {
                    Speaker.this.onInitDone(i, i2);
                }
            });
        } catch (Exception e) {
            this.initializing = false;
            markUnavailableLocked();
        }
    }

    /* JADX INFO: Access modifiers changed from: private */
    public synchronized void onInitDone(int i, int i2) {
        boolean z;
        if (i != this.generation) {
            return;
        }
        this.initializing = false;
        if (i2 == 0 && this.tts != null) {
            int language = this.tts.setLanguage(Locale.getDefault());
            if (language == -1 || language == -2) {
                language = this.tts.setLanguage(Locale.ENGLISH);
            }
            if (language == -1 || language == -2) {
                markUnavailableLocked();
                return;
            }
            try {
                this.tts.setAudioAttributes(new AudioAttributes.Builder().setUsage(1).setContentType(1).build());
                this.tts.setSpeechRate(this.rate);
            } catch (Exception e) {
            }
            this.tts.setOnUtteranceProgressListener(new UtteranceProgressListener() { // from class: com.meshmessenger.app.Speaker.2
                @Override // android.speech.tts.UtteranceProgressListener
                public void onStart(String str) {
                    Speaker speaker = Speaker.this;
                    if (str == null) {
                        str = "";
                    }
                    speaker.speakingId = str;
                    Speaker.this.callback.onStateChanged();
                }

                @Override // android.speech.tts.UtteranceProgressListener
                public void onDone(String str) {
                    Speaker.this.utteranceEnded(str);
                }

                @Override // android.speech.tts.UtteranceProgressListener
                public void onError(String str) {
                    Speaker.this.utteranceEnded(str);
                }

                @Override // android.speech.tts.UtteranceProgressListener
                public void onError(String str, int i3) {
                    Speaker.this.utteranceEnded(str);
                }

                @Override // android.speech.tts.UtteranceProgressListener
                public void onStop(String str, boolean z2) {
                    Speaker.this.utteranceEnded(str);
                }
            });
            this.ready = true;
            boolean z2 = true;
            while (true) {
                Pending pendingPoll = this.pending.poll();
                if (pendingPoll == null) {
                    return;
                }
                String str = pendingPoll.id;
                String str2 = pendingPoll.text;
                if (!z2 || !pendingPoll.flush) {
                    z = false;
                } else {
                    z = true;
                }
                doSpeak(str, str2, z);
                z2 = false;
            }
        }
        markUnavailableLocked();
    }

    /* JADX INFO: Access modifiers changed from: private */
    public synchronized void utteranceEnded(String str) {
        if (str != null) {
            this.queuedIds.remove(str);
            this.queuedAutoIds.remove(str);
            if (str.equals(this.speakingId)) {
                this.speakingId = "";
            }
            if (this.queuedIds.isEmpty() && this.speakingId.isEmpty()) {
                abandonFocus();
            }
            this.callback.onStateChanged();
        } else {
            if (this.queuedIds.isEmpty()) {
                abandonFocus();
            }
            this.callback.onStateChanged();
        }
    }

    private void markUnavailableLocked() {
        this.unavailable = true;
        this.unavailableAtMs = System.currentTimeMillis();
        this.ready = false;
        this.pending.clear();
        this.queuedIds.clear();
        this.queuedAutoIds.clear();
        this.speakingId = "";
        if (this.tts != null) {
            try {
                this.tts.shutdown();
            } catch (Exception e) {
            }
            this.tts = null;
        }
        abandonFocus();
        this.callback.onStateChanged();
        this.callback.onUnavailable();
    }

    private boolean doSpeak(String str, String str2, boolean z) {
        int iSpeak;
        if (z) {
            this.queuedIds.clear();
            this.queuedAutoIds.clear();
        }
        this.queuedIds.add(str);
        if (!z) {
            this.queuedAutoIds.add(str);
        }
        requestFocus();
        try {
            iSpeak = this.tts.speak(str2, z ? 0 : 1, null, str);
        } catch (Exception e) {
            iSpeak = -1;
        }
        if (iSpeak == -1) {
            markUnavailableLocked();
            return false;
        }
        this.callback.onStateChanged();
        return true;
    }

    private void requestFocus() {
        try {
            AudioManager audioManager = (AudioManager) this.ctx.getSystemService("audio");
            if (audioManager == null) {
                return;
            }
            if (this.focusRequest == null) {
                this.focusRequest = new AudioFocusRequest.Builder(3).setAudioAttributes(new AudioAttributes.Builder().setUsage(1).setContentType(1).build()).setOnAudioFocusChangeListener(new AudioManager.OnAudioFocusChangeListener() { // from class: com.meshmessenger.app.Speaker.3
                    @Override // android.media.AudioManager.OnAudioFocusChangeListener
                    public void onAudioFocusChange(int i) {
                        if (i == -1 || i == -2) {
                            Speaker.this.stop();
                        }
                    }
                }).build();
            }
            audioManager.requestAudioFocus(this.focusRequest);
        } catch (Exception e) {
        }
    }

    private void abandonFocus() {
        try {
            AudioManager audioManager = (AudioManager) this.ctx.getSystemService("audio");
            if (audioManager == null || this.focusRequest == null) {
                return;
            }
            audioManager.abandonAudioFocusRequest(this.focusRequest);
        } catch (Exception e) {
        }
    }
}
