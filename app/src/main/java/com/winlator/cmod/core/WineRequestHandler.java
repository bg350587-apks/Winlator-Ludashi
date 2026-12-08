package com.winlator.cmod.core;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.util.Log;

import androidx.core.content.FileProvider;

import com.winlator.cmod.container.Container;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Bidirectional Android <-> Wine request bridge on 127.0.0.1:20000.
 * Supports:
 *  1: OPEN_URL (open links in Android browser)
 *  2: GET_WINE_CLIPBOARD (Wine -> Android for UTF-16LE text AND PNG/DIB images)
 *  3: SET_WINE_CLIPBAORD (Android -> Wine for UTF-16LE text AND PNG images)
 *  4: SHARE_FILE (Windows Explorer right-click "Share to Android")
 *  5: SHOW_NOTIFICATION (route Wine notifications/message boxes to Win11 Notification Center)
 *  6: IME_FOCUS (auto-open Android soft keyboard when a Wine text field requests IME focus)
 */
public class WineRequestHandler {
    private static final String TAG = "WineRequestHandler";
    public static final int FORMAT_UNICODETEXT = 13;
    public static final int FORMAT_DIB = 8;
    public static final int FORMAT_PNG = 49354;

    public interface SessionBridgeListener {
        void onWineNotification(String title, String message);
        void onWineImeFocusChanged(boolean focused);
    }

    abstract class RequestCodes {
        static final int OPEN_URL = 1;
        static final int GET_WINE_CLIPBOARD = 2;
        static final int SET_WINE_CLIPBAORD = 3;
        static final int SHARE_FILE = 4;
        static final int SHOW_NOTIFICATION = 5;
        static final int IME_FOCUS = 6;
    }

    private final Context context;
    private volatile Container activeContainer;
    private volatile SessionBridgeListener listener;
    private ServerSocket serverSocket;
    private ExecutorService executor;

    public WineRequestHandler(Context context) {
        this.context = context;
    }

    public void setActiveContainer(Container container) {
        this.activeContainer = container;
    }

    public void setSessionBridgeListener(SessionBridgeListener listener) {
        this.listener = listener;
    }

    public void start() {
        executor = Executors.newSingleThreadExecutor();
        executor.execute(() -> {
            try {
                serverSocket = new ServerSocket(20000, 8, InetAddress.getByName("127.0.0.1"));
                while (!Thread.currentThread().isInterrupted() && !serverSocket.isClosed()) {
                    try (Socket socket = serverSocket.accept()) {
                        DataInputStream inputStream = new DataInputStream(socket.getInputStream());
                        DataOutputStream outputStream = new DataOutputStream(socket.getOutputStream());
                        int requestCode = inputStream.readInt();
                        handleRequest(inputStream, outputStream, requestCode);
                    } catch (IOException ignored) {
                    }
                }
            } catch (IOException ignored) {
            }
        });
    }

    public void stop() {
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    public void handleRequest(DataInputStream inputStream, DataOutputStream outputStream, int requestCode) throws IOException {
        switch (requestCode) {
            case RequestCodes.OPEN_URL:
                openURL(inputStream, outputStream);
                break;
            case RequestCodes.GET_WINE_CLIPBOARD:
                getWineClipboard(inputStream, outputStream);
                break;
            case RequestCodes.SET_WINE_CLIPBAORD:
                setWineClipboard(inputStream, outputStream);
                break;
            case RequestCodes.SHARE_FILE:
                shareFile(inputStream);
                break;
            case RequestCodes.SHOW_NOTIFICATION:
                showNotification(inputStream);
                break;
            case RequestCodes.IME_FOCUS:
                handleImeFocus(inputStream);
                break;
            default:
                Log.w(TAG, "Unknown WineRequestHandler code: " + requestCode);
                break;
        }
    }

    private void openURL(DataInputStream inputStream, DataOutputStream outputStream) throws IOException {
        int messageLength = inputStream.readInt();
        if (messageLength <= 0 || messageLength > 65536) return;
        byte[] data = new byte[messageLength];
        inputStream.readFully(data);
        String url = new String(data, StandardCharsets.UTF_8);
        Log.d(TAG, "OPEN_URL: " + url);
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    private void getWineClipboard(DataInputStream inputStream, DataOutputStream outputStream) throws IOException {
        int format = inputStream.readInt();
        int size = inputStream.readInt();
        if (size <= 0 || size > 32 * 1024 * 1024) return;
        byte[] data = new byte[size];
        inputStream.readFully(data);

        ClipboardManager clpm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clpm == null) return;

        if (format == FORMAT_UNICODETEXT) {
            String clipboardData = new String(data, StandardCharsets.UTF_16LE).replace("\0", "");
            ClipData clipData = ClipData.newPlainText("Winlator 11", clipboardData);
            clpm.setPrimaryClip(clipData);
        } else if (format == FORMAT_PNG || format == FORMAT_DIB) {
            try {
                Bitmap bitmap = BitmapFactory.decodeByteArray(data, 0, data.length);
                if (bitmap != null) {
                    File clipDir = new File(context.getCacheDir(), "win11_clip");
                    clipDir.mkdirs();
                    File outPng = new File(clipDir, "clipboard_image.png");
                    try (FileOutputStream fos = new FileOutputStream(outPng)) {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos);
                    }
                    bitmap.recycle();
                    Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".tileprovider", outPng);
                    ClipData clip = ClipData.newUri(context.getContentResolver(), "Winlator 11 Image", uri);
                    clpm.setPrimaryClip(clip);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Image clipboard Wine->Android failed: " + t.getMessage());
            }
        }
        Log.d(TAG, "GET_WINE_CLIPBOARD format=" + format + " size=" + size);
    }

    private void setWineClipboard(DataInputStream inputStream, DataOutputStream outputStream) throws IOException {
        ClipboardManager clipboardManager = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData clipData = clipboardManager != null ? clipboardManager.getPrimaryClip() : null;

        if (clipData != null && clipData.getItemCount() > 0) {
            ClipData.Item item = clipData.getItemAt(0);
            ClipDescription desc = clipData.getDescription();
            Uri uri = item.getUri();
            if (uri != null && desc != null && (desc.hasMimeType("image/*") || desc.hasMimeType("image/png") || desc.hasMimeType("image/jpeg"))) {
                byte[] pngBytes = readImageUriAsPng(uri);
                if (pngBytes != null && pngBytes.length > 0) {
                    outputStream.writeInt(FORMAT_PNG);
                    outputStream.writeInt(pngBytes.length);
                    outputStream.write(pngBytes);
                    outputStream.flush();
                    return;
                }
            }

            CharSequence cs = item.coerceToText(context);
            String clipText = cs != null ? cs.toString() : "";
            byte[] dataByte = (clipText + "\0").getBytes(StandardCharsets.UTF_16LE);
            outputStream.writeInt(FORMAT_UNICODETEXT);
            outputStream.writeInt(dataByte.length);
            outputStream.write(dataByte);
            outputStream.flush();
            return;
        }

        byte[] empty = "\0".getBytes(StandardCharsets.UTF_16LE);
        outputStream.writeInt(FORMAT_UNICODETEXT);
        outputStream.writeInt(empty.length);
        outputStream.write(empty);
        outputStream.flush();
    }

    private byte[] readImageUriAsPng(Uri uri) {
        try (InputStream is = context.getContentResolver().openInputStream(uri)) {
            if (is == null) return null;
            Bitmap bmp = BitmapFactory.decodeStream(is);
            if (bmp == null) return null;
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 100, baos);
            bmp.recycle();
            return baos.toByteArray();
        } catch (Throwable t) {
            Log.w(TAG, "Image clipboard Android->Wine failed: " + t.getMessage());
            return null;
        }
    }

    private void shareFile(DataInputStream inputStream) throws IOException {
        int len = inputStream.readInt();
        if (len <= 0 || len > 65536) return;
        byte[] data = new byte[len];
        inputStream.readFully(data);
        String winPath = new String(data, StandardCharsets.UTF_8).trim();
        File resolved = Win11FileShareManager.resolveWindowsPath(activeContainer, winPath);
        if (resolved != null && resolved.isFile()) {
            Win11FileShareManager.shareFileToAndroid(context, resolved);
        } else {
            Log.w(TAG, "SHARE_FILE could not resolve Windows path: " + winPath);
        }
    }

    private void showNotification(DataInputStream inputStream) throws IOException {
        int len = inputStream.readInt();
        if (len <= 0 || len > 65536) return;
        byte[] data = new byte[len];
        inputStream.readFully(data);
        String payload = new String(data, StandardCharsets.UTF_8);
        int sep = payload.indexOf('\n');
        String title = sep >= 0 ? payload.substring(0, sep) : "Windows";
        String body = sep >= 0 ? payload.substring(sep + 1) : payload;
        SessionBridgeListener l = listener;
        if (l != null) l.onWineNotification(title, body);
    }

    private void handleImeFocus(DataInputStream inputStream) throws IOException {
        int focused = inputStream.readInt();
        SessionBridgeListener l = listener;
        if (l != null) l.onWineImeFocusChanged(focused != 0);
    }
}
