package io.github.wxxsfxyzm.codecinjector.core;

import android.app.ActivityThread;
import android.app.BroadcastOptions;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Head yaw from the process that reads the earbuds (the Galaxy Buds manager, HyperOS' AirPods
 * service) to the Bluetooth process. The Bluetooth side owns a Binder sink and hands it out on
 * request; yaw then flows as one-way transactions. Both directions check the peer: broadcasts by
 * sender package, transactions by calling UID.
 */
public final class PoseLink {
    static final String ACTION_REQUEST = "io.github.wxxsfxyzm.codecinjector.action.REQUEST_POSE_SINK";
    static final String ACTION_SINK = "io.github.wxxsfxyzm.codecinjector.action.POSE_SINK";
    static final String BLUETOOTH = "com.android.bluetooth";
    private static final String EXTRA_SINK = "sink";
    private static final int TRANSACTION_YAW = IBinder.FIRST_CALL_TRANSACTION;
    private static final int TRANSACTION_REGISTER = IBinder.FIRST_CALL_TRANSACTION + 1;
    private static final String TAG = "CodecInjector";
    private static final Binder LIFE_TOKEN = new Binder();

    private PoseLink() {
    }

    // ---- earbud process side ----
    private static volatile IBinder sink;
    private static volatile IBinder registeredSink;
    private static boolean registered;
    private static long lastRequestMs;
    private static Handler handler;

    /**
     * Sends the head yaw and pitch in radians (yaw positive = turned left, pitch positive = looking
     * up); asks for the sink first when there is none.
     */
    public static void send(float yaw, float pitch) {
        IBinder target = sink;
        if (target == null) {
            request();
            return;
        }
        if (registeredSink != target) {
            Parcel life = Parcel.obtain();
            try {
                life.writeStrongBinder(LIFE_TOKEN);
                target.transact(TRANSACTION_REGISTER, life, null, IBinder.FLAG_ONEWAY);
                registeredSink = target;
            } catch (RemoteException error) {
                sink = null;
                registeredSink = null;
                request();
                return;
            } finally {
                life.recycle();
            }
        }
        Parcel data = Parcel.obtain();
        try {
            data.writeFloat(yaw);
            data.writeFloat(pitch);
            target.transact(TRANSACTION_YAW, data, null, IBinder.FLAG_ONEWAY);
        } catch (RemoteException error) {
            sink = null;
            registeredSink = null;
            request();
        } finally {
            data.recycle();
        }
    }

    public static synchronized void request() {
        Context context = ActivityThread.currentApplication();
        if (context == null) return;
        if (!registered) {
            registered = true;
            HandlerThread thread = new HandlerThread("PoseLink");
            thread.start();
            handler = new Handler(thread.getLooper());
            context.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context ctx, Intent intent) {
                    if (!BLUETOOTH.equals(getSentFromPackage())) return;
                    Bundle extras = intent.getExtras();
                    IBinder binder = extras == null ? null : extras.getBinder(EXTRA_SINK);
                    if (binder == null) return;
                    sink = binder;
                    Log.w(TAG, "stage=pose_link event=sink_received");
                }
            }, new IntentFilter(ACTION_SINK), null, handler, Context.RECEIVER_EXPORTED);
        }
        long now = System.currentTimeMillis();
        if (now - lastRequestMs < 2000) return;
        lastRequestMs = now;
        context.sendBroadcast(new Intent(ACTION_REQUEST).setPackage(BLUETOOTH), null, identity());
    }

    static Bundle identity() {
        BroadcastOptions options = BroadcastOptions.makeBasic();
        options.setShareIdentityEnabled(true);
        return options.toBundle();
    }

    // ---- Bluetooth side ----
    public interface PoseConsumer {
        void accept(float yaw, float pitch);
    }

    /** Serves the sink to the given packages. */
    static void serve(Context context, Handler handler, PoseConsumer consumer, Set<String> senders) {
        Set<Integer> uids = new HashSet<>();
        for (String sender : senders) {
            try {
                uids.add(context.getPackageManager().getPackageUid(sender, 0));
            } catch (PackageManager.NameNotFoundException ignored) {
                // not installed
            }
        }
        if (uids.isEmpty()) return;
        final Map<IBinder, IBinder.DeathRecipient> peers = new HashMap<>();
        Binder binder = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (!uids.contains(Binder.getCallingUid())) return false;
                if (code == TRANSACTION_REGISTER) {
                    IBinder peer = data.readStrongBinder();
                    if (peer == null) return true;
                    synchronized (peers) {
                        if (peers.containsKey(peer)) return true;
                        IBinder.DeathRecipient recipient = new IBinder.DeathRecipient() {
                            @Override public void binderDied() {
                                synchronized (peers) {
                                    peers.remove(peer);
                                }
                                // The new sensor owner has not reported a pose yet. Do not leave
                                // the renderer pointing wherever the dead process last turned.
                                consumer.accept(0f, 0f);
                                Log.w(TAG, "stage=pose_link event=sink_died reset=1");
                            }
                        };
                        try {
                            peer.linkToDeath(recipient, 0);
                            peers.put(peer, recipient);
                        } catch (RemoteException error) {
                            consumer.accept(0f, 0f);
                            Log.w(TAG, "stage=pose_link event=sink_died reset=1 already_dead=1");
                        }
                    }
                    return true;
                }
                if (code != TRANSACTION_YAW) return false;
                float yaw = data.readFloat();
                float pitch = data.dataAvail() >= 4 ? data.readFloat() : 0f;
                consumer.accept(yaw, pitch);
                return true;
            }
        };
        context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                String sender = getSentFromPackage();
                if (sender == null || !senders.contains(sender)) return;
                Bundle extras = new Bundle();
                extras.putBinder(EXTRA_SINK, binder);
                ctx.sendBroadcast(new Intent(ACTION_SINK).setPackage(sender).putExtras(extras),
                        null, identity());
                Log.w(TAG, "stage=pose_link event=sink_sent to=" + sender);
            }
        }, new IntentFilter(ACTION_REQUEST), null, handler, Context.RECEIVER_EXPORTED);
    }
}
