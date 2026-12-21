package vn.nhanban.pickertest;

import android.app.Activity;
import android.content.ContentUris;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Log;
import android.widget.TextView;

import java.io.InputStream;
import java.util.Arrays;

/**
 * Mimics the Facebook Lite photo/selfie flow that was dead in the box:
 *   1. AndroidX-style permission request (POST_NOTIFICATIONS)
 *   2. Framework requestPermissions (POST_NOTIFICATIONS)   <- first request
 *   3. Framework requestPermissions (READ_MEDIA_IMAGES+CAMERA) <- second
 *      request; 1.18-1.21 returned EMPTY arrays here because the first
 *      result bypassed Activity.dispatchActivityResult and left
 *      mHasCurrentPermissionsRequest set forever.
 *   4. MediaStore.Files query (rows + non-null _data + openable image)
 *   5. ACTION_GET_CONTENT image/* -> in-box gallery -> pick -> readable Uri
 * Every step logs PICKERTEST PASS/FAIL; final line PICKERTEST ALL-PASS.
 */
public class MainActivity extends Activity {
    private static final String TAG = "PICKERTEST";
    private TextView view;
    private int failures = 0;
    private Uri cameraOutput;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        view = new TextView(this);
        view.setTextSize(20);
        view.setText("PickerTest running");
        setContentView(view);
        Log.i(TAG, "START checkSelf READ_MEDIA_IMAGES="
                + checkSelfPermission("android.permission.READ_MEDIA_IMAGES")
                + " CAMERA=" + checkSelfPermission("android.permission.CAMERA")
                + " POST_NOTIFICATIONS="
                + checkSelfPermission("android.permission.POST_NOTIFICATIONS"));
        // Step 1: AndroidX RequestMultiplePermissions shape.
        Intent androidx = new Intent(
                "androidx.activity.result.contract.action.REQUEST_PERMISSIONS");
        androidx.putExtra("androidx.activity.result.contract.extra.PERMISSIONS",
                new String[]{"android.permission.POST_NOTIFICATIONS"});
        startActivityForResult(androidx, 100);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 100) {
            int[] grants = data == null ? null : data.getIntArrayExtra(
                    "androidx.activity.result.contract.extra.PERMISSION_GRANT_RESULTS");
            check("androidx-permission-result",
                    resultCode == RESULT_OK && grants != null && grants.length == 1
                            && grants[0] == PackageManager.PERMISSION_GRANTED,
                    "resultCode=" + resultCode + " grants=" + Arrays.toString(grants));
            // Step 2: framework requestPermissions, first time.
            requestPermissions(
                    new String[]{"android.permission.POST_NOTIFICATIONS"}, 101);
        } else if (requestCode == 103) {
            Uri uri = data == null ? null : data.getData();
            long bytes = -1;
            String type = null;
            if (uri != null) {
                try {
                    type = getContentResolver().getType(uri);
                    try (InputStream in = getContentResolver().openInputStream(uri)) {
                        byte[] buf = new byte[8192];
                        bytes = 0;
                        int n;
                        while (in != null && (n = in.read(buf)) > 0) bytes += n;
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "picked uri open failed", t);
                }
            }
            check("get-content-picked-readable",
                    resultCode == RESULT_OK && uri != null && bytes > 0,
                    "resultCode=" + resultCode + " uri=" + uri
                            + " type=" + type + " bytes=" + bytes);
            // Step 6 (1.23): real photo-picker action string.
            Intent pickImages = new Intent("android.provider.action.PICK_IMAGES");
            pickImages.setType("image/*");
            Log.i(TAG, "STEP launching PICK_IMAGES, CI taps first gallery item");
            startActivityForResult(pickImages, 104);
        } else if (requestCode == 104) {
            Uri uri = data == null ? null : data.getData();
            check("pick-images-picked",
                    resultCode == RESULT_OK && uri != null,
                    "resultCode=" + resultCode + " uri=" + uri);
            // Step 7 (1.23): camera contract with EXTRA_OUTPUT file.
            try {
                android.content.ContentValues values =
                        new android.content.ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME,
                        "pickertest-camera.jpg");
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                cameraOutput = getContentResolver().insert(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            } catch (Throwable th) {
                Log.e(TAG, "camera output insert failed", th);
            }
            Intent capture = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            if (cameraOutput != null) {
                capture.putExtra(MediaStore.EXTRA_OUTPUT, cameraOutput);
            }
            Log.i(TAG, "STEP launching IMAGE_CAPTURE, CI taps first gallery item");
            startActivityForResult(capture, 105);
        } else if (requestCode == 105) {
            long bytes = -1;
            if (cameraOutput != null) {
                try (InputStream in =
                             getContentResolver().openInputStream(cameraOutput)) {
                    byte[] buf = new byte[8192];
                    bytes = 0;
                    int n;
                    while (in != null && (n = in.read(buf)) > 0) bytes += n;
                } catch (Throwable th) {
                    Log.e(TAG, "camera output open failed", th);
                }
            }
            check("image-capture-extra-output-filled",
                    resultCode == RESULT_OK && bytes > 0,
                    "resultCode=" + resultCode + " output=" + cameraOutput
                            + " bytes=" + bytes);
            finishTest();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 101) {
            check("framework-permission-first",
                    permissions.length == 1 && grantResults.length == 1
                            && grantResults[0] == PackageManager.PERMISSION_GRANTED,
                    "perms=" + Arrays.toString(permissions)
                            + " grants=" + Arrays.toString(grantResults));
            // Step 3: second framework request — the regression case.
            requestPermissions(new String[]{
                    "android.permission.READ_MEDIA_IMAGES",
                    "android.permission.ACCESS_MEDIA_LOCATION",
                    "android.permission.CAMERA"}, 102);
        } else if (requestCode == 102) {
            boolean ok = permissions.length == 3 && grantResults.length == 3
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED
                    && grantResults[2] == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(
                            "android.permission.POST_NOTIFICATIONS")
                            == PackageManager.PERMISSION_GRANTED;
            check("framework-permission-second-not-empty", ok,
                    "perms=" + Arrays.toString(permissions)
                            + " grants=" + Arrays.toString(grantResults));
            queryMediaThenPick();
        }
    }

    private void queryMediaThenPick() {
        int rows = 0;
        int dataNonNull = 0;
        long firstImageId = -1;
        String error = null;
        try (Cursor c = getContentResolver().query(
                MediaStore.Files.getContentUri("external"),
                new String[]{MediaStore.Files.FileColumns._ID,
                        MediaStore.Files.FileColumns.MEDIA_TYPE,
                        MediaStore.Files.FileColumns.DATA,
                        MediaStore.Files.FileColumns.MIME_TYPE},
                MediaStore.Files.FileColumns.MEDIA_TYPE + "=?",
                new String[]{String.valueOf(
                        MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE)},
                MediaStore.Files.FileColumns.DATE_MODIFIED + " DESC")) {
            if (c != null) {
                int idIdx = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID);
                int dataIdx = c.getColumnIndex(MediaStore.Files.FileColumns.DATA);
                while (c.moveToNext()) {
                    rows++;
                    if (firstImageId < 0) firstImageId = c.getLong(idIdx);
                    if (dataIdx >= 0 && c.getString(dataIdx) != null) dataNonNull++;
                }
            }
        } catch (Throwable t) {
            error = String.valueOf(t);
            Log.e(TAG, "Files query failed", t);
        }
        check("mediastore-files-rows", rows > 0 && dataNonNull > 0,
                "rows=" + rows + " dataNonNull=" + dataNonNull + " error=" + error);

        long openBytes = -1;
        if (firstImageId >= 0) {
            Uri uri = ContentUris.withAppendedId(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, firstImageId);
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                byte[] buf = new byte[8192];
                openBytes = 0;
                int n;
                while (in != null && (n = in.read(buf)) > 0) openBytes += n;
            } catch (Throwable t) {
                Log.e(TAG, "open first image failed", t);
            }
        }
        check("mediastore-open-image", openBytes > 0, "bytes=" + openBytes);

        // Step 5: picker like Facebook's upload button.
        Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
        pick.setType("image/*");
        pick.addCategory(Intent.CATEGORY_OPENABLE);
        Log.i(TAG, "STEP launching GET_CONTENT, CI taps first gallery item");
        startActivityForResult(pick, 103);
    }

    private void check(String name, boolean ok, String detail) {
        if (!ok) failures++;
        Log.i(TAG, (ok ? "PASS " : "FAIL ") + name + " " + detail);
        view.setText((ok ? "PASS " : "FAIL ") + name + "\n" + detail);
    }

    private void finishTest() {
        if (failures == 0) {
            Log.i(TAG, "ALL-PASS");
            view.setText("ALL-PASS");
        } else {
            Log.i(TAG, "ALL-FAIL failures=" + failures);
            view.setText("ALL-FAIL failures=" + failures);
        }
    }
}
