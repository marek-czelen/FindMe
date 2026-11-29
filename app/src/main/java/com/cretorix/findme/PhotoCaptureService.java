package com.cretorix.findme;

import static android.Manifest.permission.CAMERA;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.TotalCaptureResult;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.telephony.SmsManager;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.view.WindowManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Queue;

public final class PhotoCaptureService extends Service {
    static final String COMMAND_PHOTO_REQUEST = "?photo?";

    private static final String TAG = "FindMePhotoCapture";
    private static final String PREFS_NAME = "emergency_photo_capture";
    private static final String PREF_ARMED = "camera_armed";
    private static final String CHANNEL_ID = "FindMe.EmergencyCamera";
    private static final int NOTIFICATION_ID = 2;

    private static final String ACTION_ARM = "com.cretorix.findme.action.PHOTO_ARM";
    private static final String ACTION_CAPTURE = "com.cretorix.findme.action.PHOTO_CAPTURE";
    private static final String ACTION_INTERNAL_CAPTURE =
            "com.cretorix.findme.action.PHOTO_INTERNAL_CAPTURE";
    private static final String ACTION_INTERNAL_DISARM =
            "com.cretorix.findme.action.PHOTO_INTERNAL_DISARM";
    private static final String EXTRA_RECIPIENTS = "photo_recipients";

    private static volatile boolean running;
    private static volatile boolean armed;

    private final Handler mainHandler = new Handler(android.os.Looper.getMainLooper());
    private final Queue<PhotoRequest> requests = new ArrayDeque<>();
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private CameraCapture activeCameraCapture;
    private PhotoRequest activeRequest;
    private PowerManager.WakeLock captureWakeLock;
    private boolean foregroundStarted;
    private boolean receiverRegistered;
    private int cameraIndex;

    private final BroadcastReceiver commandReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (ACTION_INTERNAL_CAPTURE.equals(intent.getAction())) {
                ArrayList<String> recipients = intent.getStringArrayListExtra(EXTRA_RECIPIENTS);
                enqueueRequest(recipients);
            } else if (ACTION_INTERNAL_DISARM.equals(intent.getAction())) {
                armed = false;
                stopIfIdle();
            }
        }
    };

    static boolean isArmed(Context context) {
        return context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(PREF_ARMED, false);
    }

    static boolean arm(Context context) {
        if (!hasCameraPermission(context) || !hasNotificationPermission(context)) {
            return false;
        }
        context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_ARMED, true)
                .apply();
        Intent intent = new Intent(context, PhotoCaptureService.class).setAction(ACTION_ARM);
        try {
            ContextCompat.startForegroundService(context, intent);
            return true;
        } catch (IllegalStateException | SecurityException exception) {
            setArmedPreference(context, false);
            Log.e(TAG, "Unable to start camera standby service", exception);
            return false;
        }
    }

    static void resumeArmed(Context context) {
        if (!isArmed(context)) {
            return;
        }
        if (!hasCameraPermission(context) || !hasNotificationPermission(context)) {
            setArmedPreference(context, false);
            return;
        }
        if (!running) {
            arm(context);
        }
    }

    static void disarm(Context context) {
        setArmedPreference(context, false);
        context.sendBroadcast(new Intent(ACTION_INTERNAL_DISARM)
                .setPackage(context.getPackageName()));
    }

    static boolean requestCaptureFromSms(Context context, String destination) {
        // A camera foreground service cannot be created from the background SMS receiver.
        if (destination == null || destination.trim().isEmpty()
                || !isArmed(context) || !running || !armed
                || !hasCameraPermission(context) || !hasNotificationPermission(context)) {
            return false;
        }
        ArrayList<String> recipients = new ArrayList<>();
        recipients.add(destination.trim());
        dispatchCapture(context, recipients);
        return true;
    }

    static boolean requestCaptureFromUi(Context context, ArrayList<String> recipients) {
        ArrayList<String> validRecipients = normalizeRecipients(recipients);
        if (validRecipients.isEmpty() || !hasCameraPermission(context)) {
            return false;
        }
        if (running) {
            dispatchCapture(context, validRecipients);
            return true;
        }

        Intent intent = new Intent(context, PhotoCaptureService.class)
                .setAction(ACTION_CAPTURE)
                .putStringArrayListExtra(EXTRA_RECIPIENTS, validRecipients);
        try {
            ContextCompat.startForegroundService(context, intent);
            return true;
        } catch (IllegalStateException | SecurityException exception) {
            Log.e(TAG, "Unable to start one-time camera capture", exception);
            return false;
        }
    }

    static void reportNotReady(Context context, String destination) {
        if (destination == null || destination.trim().isEmpty()
                || ContextCompat.checkSelfPermission(context, android.Manifest.permission.SEND_SMS)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            SmsManager.getDefault().sendTextMessage(
                    destination,
                    null,
                    context.getString(R.string.photo_camera_not_ready),
                    null,
                    null);
        } catch (IllegalArgumentException | SecurityException exception) {
            Log.w(TAG, "Unable to report that camera standby is unavailable", exception);
        }
    }

    private static boolean hasCameraPermission(Context context) {
        return ContextCompat.checkSelfPermission(context, CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean hasNotificationPermission(Context context) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                || ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    private static void setArmedPreference(Context context, boolean value) {
        context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_ARMED, value)
                .apply();
    }

    private static ArrayList<String> normalizeRecipients(ArrayList<String> recipients) {
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        if (recipients != null) {
            for (String recipient : recipients) {
                if (recipient != null && !recipient.trim().isEmpty()) {
                    unique.add(recipient.trim());
                }
            }
        }
        return new ArrayList<>(unique);
    }

    private static void dispatchCapture(Context context, ArrayList<String> recipients) {
        context.sendBroadcast(new Intent(ACTION_INTERNAL_CAPTURE)
                .setPackage(context.getPackageName())
                .putStringArrayListExtra(EXTRA_RECIPIENTS, recipients));
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        armed = isArmed(this);
        createNotificationChannel();

        cameraThread = new HandlerThread("FindMePhotoCamera");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());

        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_INTERNAL_CAPTURE);
        filter.addAction(ACTION_INTERNAL_DISARM);
        ContextCompat.registerReceiver(
                this,
                commandReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED);
        receiverRegistered = true;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (intent == null) {
            if (!isArmed(this) || !hasCameraPermission(this) || !hasNotificationPermission(this)) {
                setArmedPreference(this, false);
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            armed = true;
            if (!tryStartCameraForeground()) {
                setArmedPreference(this, false);
                armed = false;
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            return START_STICKY;
        }

        if (ACTION_ARM.equals(action)) {
            if (!hasCameraPermission(this) || !hasNotificationPermission(this)) {
                setArmedPreference(this, false);
                armed = false;
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            armed = true;
            if (!tryStartCameraForeground()) {
                setArmedPreference(this, false);
                armed = false;
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            return START_STICKY;
        }

        if (ACTION_CAPTURE.equals(action)) {
            if (!hasCameraPermission(this)) {
                reportFailure(intent.getStringArrayListExtra(EXTRA_RECIPIENTS));
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            armed = isArmed(this);
            if (!foregroundStarted) {
                if (!tryStartCameraForeground()) {
                    reportFailure(intent.getStringArrayListExtra(EXTRA_RECIPIENTS));
                    stopSelf(startId);
                    return START_NOT_STICKY;
                }
            }
            ArrayList<String> recipients = intent.getStringArrayListExtra(EXTRA_RECIPIENTS);
            enqueueRequest(recipients);
            return armed ? START_STICKY : START_NOT_STICKY;
        }

        stopSelf(startId);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        armed = false;
        PhotoRequest interruptedRequest = activeRequest;
        activeRequest = null;
        if (activeCameraCapture != null) {
            activeCameraCapture.cancel();
            activeCameraCapture = null;
        }
        if (interruptedRequest != null) {
            reportFailure(interruptedRequest.recipients);
            deletePhotos(interruptedRequest.photos);
        }
        releaseCaptureWakeLock();
        requests.clear();
        if (receiverRegistered) {
            unregisterReceiver(commandReceiver);
            receiverRegistered = false;
        }
        if (cameraThread != null) {
            cameraThread.quitSafely();
        }
        super.onDestroy();
    }

    private void startCameraForeground() {
        Notification notification = buildNotification(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
        foregroundStarted = true;
    }

    private boolean tryStartCameraForeground() {
        try {
            startCameraForeground();
            return true;
        } catch (IllegalStateException | SecurityException exception) {
            Log.e(TAG, "Unable to enter camera foreground mode", exception);
            return false;
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.photo_camera_channel),
                NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    private Notification buildNotification(boolean capturing) {
        Intent openApp = new Intent(this, SettingsActivity.class);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this,
                NOTIFICATION_ID,
                openApp,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_location)
                .setContentTitle(getString(R.string.photo_camera_notification_title))
                .setContentText(getString(capturing
                        ? R.string.photo_camera_notification_capturing
                        : armed
                        ? R.string.photo_camera_notification_ready
                        : R.string.photo_camera_notification_starting))
                .setContentIntent(contentIntent)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    private void updateNotification(boolean capturing) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.notify(NOTIFICATION_ID, buildNotification(capturing));
    }

    private void enqueueRequest(@Nullable ArrayList<String> recipients) {
        ArrayList<String> normalizedRecipients = normalizeRecipients(recipients);
        if (normalizedRecipients.isEmpty()) {
            return;
        }
        requests.add(new PhotoRequest(normalizedRecipients));
        startNextRequest();
    }

    private void startNextRequest() {
        if (activeRequest != null) {
            return;
        }
        activeRequest = requests.poll();
        if (activeRequest == null) {
            stopIfIdle();
            return;
        }
        acquireCaptureWakeLock();
        cameraIndex = 0;
        updateNotification(true);
        captureNextCamera();
    }

    private void captureNextCamera() {
        if (activeRequest == null) {
            return;
        }
        if (cameraIndex >= CAMERA_FACINGS.length) {
            sendCapturedImages(activeRequest);
            return;
        }

        final String cameraId;
        try {
            cameraId = findCameraId(CAMERA_FACINGS[cameraIndex]);
        } catch (CameraAccessException | SecurityException exception) {
            failActiveRequest(exception);
            return;
        }
        if (cameraId == null) {
            failActiveRequest(new IOException("Required camera is unavailable"));
            return;
        }

        CameraCapture capture = new CameraCapture((file, error) ->
                mainHandler.post(() -> onCameraCaptureFinished(file, error)));
        activeCameraCapture = capture;
        cameraHandler.post(() -> capture.start(cameraId));
    }

    private static final int[] CAMERA_FACINGS = {
            CameraCharacteristics.LENS_FACING_FRONT,
            CameraCharacteristics.LENS_FACING_BACK
    };

    @Nullable
    private String findCameraId(int lensFacing) throws CameraAccessException {
        CameraManager cameraManager = getSystemService(CameraManager.class);
        for (String cameraId : cameraManager.getCameraIdList()) {
            CameraCharacteristics characteristics = cameraManager.getCameraCharacteristics(cameraId);
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == lensFacing) {
                return cameraId;
            }
        }
        return null;
    }

    private void onCameraCaptureFinished(@Nullable File file, @Nullable Exception error) {
        activeCameraCapture = null;
        if (activeRequest == null) {
            deletePhoto(file);
            return;
        }
        if (error != null || file == null) {
            failActiveRequest(error == null ? new IOException("Camera returned no image") : error);
            return;
        }
        activeRequest.photos.add(file);
        cameraIndex++;
        captureNextCamera();
    }

    private void sendCapturedImages(PhotoRequest request) {
        SmsRepository repository = new SmsRepository(this);
        request.pendingSends = request.photos.size() * request.recipients.size();
        if (request.pendingSends == 0) {
            failActiveRequest(new IOException("No photos were captured"));
            return;
        }
        for (String recipient : request.recipients) {
            for (int index = 0; index < request.photos.size(); index++) {
                File photo = request.photos.get(index);
                int caption = index == 0
                        ? R.string.photo_front_caption
                        : R.string.photo_back_caption;
                try {
                    Uri mediaUri = FileProvider.getUriForFile(
                            this,
                            SmsRepository.FILE_PROVIDER_AUTHORITY,
                            photo);
                    repository.sendEmergencyPhotoAsync(
                            recipient,
                            getString(caption),
                            mediaUri,
                            new SmsRepository.SendCallback() {
                                @Override
                                public void onSuccess() {
                                    onPhotoSendFinished(request, false);
                                }

                                @Override
                                public void onError(int messageRes) {
                                    Log.w(TAG, "MMS photo send failed with resource " + messageRes);
                                    onPhotoSendFinished(request, true);
                                }
                            });
                } catch (IllegalArgumentException exception) {
                    Log.w(TAG, "Unable to create a photo MMS attachment", exception);
                    onPhotoSendFinished(request, true);
                }
            }
        }
    }

    private void onPhotoSendFinished(PhotoRequest request, boolean failed) {
        if (activeRequest != request) {
            return;
        }
        request.sendFailed |= failed;
        request.pendingSends--;
        if (request.pendingSends > 0) {
            return;
        }
        if (request.sendFailed) {
            reportFailure(request.recipients);
        }
        deletePhotos(request.photos);
        activeRequest = null;
        releaseCaptureWakeLock();
        updateNotification(false);
        startNextRequest();
    }

    private void failActiveRequest(Exception exception) {
        Log.w(TAG, "Unable to capture emergency photos", exception);
        if (activeRequest != null) {
            reportFailure(activeRequest.recipients);
            deletePhotos(activeRequest.photos);
            activeRequest = null;
        }
        releaseCaptureWakeLock();
        activeCameraCapture = null;
        updateNotification(false);
        startNextRequest();
    }

    private void reportFailure(@Nullable ArrayList<String> recipients) {
        if (recipients == null
                || ContextCompat.checkSelfPermission(this, android.Manifest.permission.SEND_SMS)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        for (String recipient : recipients) {
            try {
                SmsManager.getDefault().sendTextMessage(
                        recipient,
                        null,
                        getString(R.string.photo_capture_failed),
                        null,
                        null);
            } catch (IllegalArgumentException | SecurityException exception) {
                Log.w(TAG, "Unable to report a failed photo request", exception);
            }
        }
    }

    private void stopIfIdle() {
        if (armed || activeRequest != null || !requests.isEmpty()) {
            return;
        }
        releaseCaptureWakeLock();
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            foregroundStarted = false;
        }
        stopSelf();
    }

    private void acquireCaptureWakeLock() {
        if (captureWakeLock == null) {
            PowerManager powerManager = getSystemService(PowerManager.class);
            captureWakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "FindMe:EmergencyPhotoCapture");
            captureWakeLock.setReferenceCounted(false);
        }
        if (!captureWakeLock.isHeld()) {
            captureWakeLock.acquire(5 * 60_000L);
        }
    }

    private void releaseCaptureWakeLock() {
        if (captureWakeLock != null && captureWakeLock.isHeld()) {
            captureWakeLock.release();
        }
    }

    private void deletePhotos(Iterable<File> photos) {
        for (File photo : photos) {
            deletePhoto(photo);
        }
    }

    private void deletePhoto(@Nullable File photo) {
        if (photo != null && photo.exists() && !photo.delete()) {
            Log.w(TAG, "Unable to remove temporary photo " + photo.getName());
        }
    }

    private final class CameraCapture {
        private final CaptureCallback callback;
        private final Runnable timeout = () -> finish(null, new IOException("Camera capture timed out"));
        private CameraDevice camera;
        private CameraCaptureSession session;
        private ImageReader imageReader;
        private boolean finished;

        CameraCapture(CaptureCallback callback) {
            this.callback = callback;
        }

        void start(String cameraId) {
            cameraHandler.postDelayed(timeout, 30_000L);
            try {
                CameraManager manager = getSystemService(CameraManager.class);
                CameraCharacteristics characteristics =
                        manager.getCameraCharacteristics(cameraId);
                Size size = chooseJpegSize(characteristics);
                if (size == null) {
                    finish(null, new IOException("Camera has no JPEG output size"));
                    return;
                }
                imageReader = ImageReader.newInstance(
                        size.getWidth(),
                        size.getHeight(),
                        ImageFormat.JPEG,
                        2);
                imageReader.setOnImageAvailableListener(this::onImageAvailable, cameraHandler);
                manager.openCamera(cameraId, new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(@NonNull CameraDevice openedCamera) {
                        camera = openedCamera;
                        createSession(characteristics);
                    }

                    @Override
                    public void onDisconnected(@NonNull CameraDevice disconnectedCamera) {
                        disconnectedCamera.close();
                        finish(null, new IOException("Camera disconnected"));
                    }

                    @Override
                    public void onError(@NonNull CameraDevice failedCamera, int error) {
                        failedCamera.close();
                        finish(null, new IOException("Camera failed with error " + error));
                    }
                }, cameraHandler);
            } catch (CameraAccessException | SecurityException | IllegalArgumentException exception) {
                finish(null, exception);
            }
        }

        void cancel() {
            finish(null, new IOException("Photo capture service stopped"));
        }

        private void createSession(CameraCharacteristics characteristics) {
            try {
                camera.createCaptureSession(
                        java.util.Collections.singletonList(imageReader.getSurface()),
                        new CameraCaptureSession.StateCallback() {
                            @Override
                            public void onConfigured(@NonNull CameraCaptureSession configuredSession) {
                                session = configuredSession;
                                captureStill(characteristics);
                            }

                            @Override
                            public void onConfigureFailed(@NonNull CameraCaptureSession failedSession) {
                                finish(null, new IOException("Unable to configure camera capture"));
                            }
                        },
                        cameraHandler);
            } catch (CameraAccessException | IllegalStateException exception) {
                finish(null, exception);
            }
        }

        private void captureStill(CameraCharacteristics characteristics) {
            try {
                CaptureRequest.Builder request =
                        camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                request.addTarget(imageReader.getSurface());
                request.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation(characteristics));
                request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                session.capture(request.build(), new CameraCaptureSession.CaptureCallback() {
                    @Override
                    public void onCaptureFailed(
                            @NonNull CameraCaptureSession captureSession,
                            @NonNull CaptureRequest captureRequest,
                            @NonNull CaptureFailure failure) {
                        finish(null, new IOException(
                                "Still capture failed with reason " + failure.getReason()));
                    }

                    @Override
                    public void onCaptureCompleted(
                            @NonNull CameraCaptureSession captureSession,
                            @NonNull CaptureRequest captureRequest,
                            @NonNull TotalCaptureResult result) {
                    }
                }, cameraHandler);
            } catch (CameraAccessException | IllegalStateException exception) {
                finish(null, exception);
            }
        }

        private void onImageAvailable(ImageReader reader) {
            Image image = null;
            try {
                image = reader.acquireNextImage();
                if (image == null) {
                    return;
                }
                ByteBuffer buffer = image.getPlanes()[0].getBuffer();
                byte[] jpeg = new byte[buffer.remaining()];
                buffer.get(jpeg);
                finish(writePhoto(jpeg), null);
            } catch (IOException | IllegalStateException exception) {
                finish(null, exception);
            } finally {
                if (image != null) {
                    image.close();
                }
            }
        }

        private File writePhoto(byte[] jpeg) throws IOException {
            File directory = new File(getCacheDir(), "photos");
            if (!directory.exists() && !directory.mkdirs()) {
                throw new IOException("Unable to create photo cache directory");
            }
            File photo = File.createTempFile("capture-", ".jpg", directory);
            try (FileOutputStream output = new FileOutputStream(photo)) {
                output.write(jpeg);
            } catch (IOException exception) {
                //noinspection ResultOfMethodCallIgnored
                photo.delete();
                throw exception;
            }
            return photo;
        }

        private Size chooseJpegSize(CameraCharacteristics characteristics) {
            android.hardware.camera2.params.StreamConfigurationMap map =
                    characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) {
                return null;
            }
            Size[] sizes = map.getOutputSizes(ImageFormat.JPEG);
            if (sizes == null || sizes.length == 0) {
                return null;
            }
            final long targetMaxPixels = 1_500_000L;
            Size bestUnderLimit = null;
            Size smallestOverLimit = null;
            for (Size size : sizes) {
                long pixels = (long) size.getWidth() * size.getHeight();
                if (pixels <= targetMaxPixels
                        && (bestUnderLimit == null
                        || pixels > (long) bestUnderLimit.getWidth() * bestUnderLimit.getHeight())) {
                    bestUnderLimit = size;
                } else if (pixels > targetMaxPixels
                        && (smallestOverLimit == null
                        || pixels < (long) smallestOverLimit.getWidth()
                        * smallestOverLimit.getHeight())) {
                    smallestOverLimit = size;
                }
            }
            return bestUnderLimit != null ? bestUnderLimit : smallestOverLimit;
        }

        private int jpegOrientation(CameraCharacteristics characteristics) {
            Integer sensorOrientation =
                    characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            if (sensorOrientation == null) {
                return 0;
            }
            int rotation = Surface.ROTATION_0;
            WindowManager windowManager = getSystemService(WindowManager.class);
            if (windowManager != null && windowManager.getDefaultDisplay() != null) {
                rotation = windowManager.getDefaultDisplay().getRotation();
            }
            int deviceDegrees;
            switch (rotation) {
                case Surface.ROTATION_90:
                    deviceDegrees = 90;
                    break;
                case Surface.ROTATION_180:
                    deviceDegrees = 180;
                    break;
                case Surface.ROTATION_270:
                    deviceDegrees = 270;
                    break;
                default:
                    deviceDegrees = 0;
                    break;
            }
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            int orientation = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT
                    ? sensorOrientation + deviceDegrees
                    : sensorOrientation - deviceDegrees;
            return (orientation + 360) % 360;
        }

        private void finish(@Nullable File photo, @Nullable Exception error) {
            if (finished) {
                deletePhoto(photo);
                return;
            }
            finished = true;
            cameraHandler.removeCallbacks(timeout);
            closeResources();
            callback.onFinished(photo, error);
        }

        private void closeResources() {
            if (session != null) {
                session.close();
                session = null;
            }
            if (camera != null) {
                camera.close();
                camera = null;
            }
            if (imageReader != null) {
                imageReader.close();
                imageReader = null;
            }
        }
    }

    private interface CaptureCallback {
        void onFinished(@Nullable File photo, @Nullable Exception error);
    }

    private static final class PhotoRequest {
        final ArrayList<String> recipients;
        final ArrayList<File> photos = new ArrayList<>();
        int pendingSends;
        boolean sendFailed;

        PhotoRequest(ArrayList<String> recipients) {
            this.recipients = recipients;
        }
    }
}
