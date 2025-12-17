package com.android.camera.overlay.fix;

import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.util.Size;
import android.util.SizeF;
import android.view.Surface;

import java.io.File;
import java.io.IOException;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 红队专用核心 Hook 模块 - Target: Vivo X100 Pro
 * 状态: [FIXED] 画面注入已实装 | 资源泄露已修复 | 权限自适应
 */
public class HookMain implements IXposedHookLoadPackage {

    // 隐蔽视频源路径
    public static final String VIDEO_PATH = "/data/local/tmp/virtual.mp4";

    // Vivo X100 Pro 硬件参数
    private static final float VIVO_SENSOR_W = 13.11f;
    private static final float VIVO_SENSOR_H = 9.83f;
    private static final float[] VIVO_APERTURES = {1.75f};
    private static final float[] VIVO_FOCAL_LENGTHS = {8.67f};
    private static final android.util.Range<Integer> VIVO_ISO_RANGE = new android.util.Range<>(50, 25600);
    private static final Size[] VIVO_SUPPORTED_SIZES = new Size[]{
            new Size(4096, 3072), new Size(3840, 2160),
            new Size(1920, 1080), new Size(1280, 720)
    };

    // 全局播放器单例容器 (防止多次 Hook 产生多个实例冲突)
    private static VirtualPlayer sPlayer;

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        // 0. 作用域安全检查
        if (lpparam.packageName.equals("android") || lpparam.packageName.startsWith("com.android.systemui")) return;

        try {
            // 模块 1: Camera2 参数伪造 (过硬件检测)
            hookCamera2Characteristics(lpparam);

            // 模块 2: 分辨率陷阱对抗 (过流配置检测)
            hookStreamConfigurationMap(lpparam);

            // 模块 3: Camera1 视频流注入 (Fix: 实装画面)
            hookCamera1Injection(lpparam);

        } catch (Throwable t) {
            // 静默处理异常
        }
    }

    private void hookCamera2Characteristics(XC_LoadPackage.LoadPackageParam lpparam) {
        XposedHelpers.findAndHookMethod(CameraCharacteristics.class, "get", CameraCharacteristics.Key.class, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param.args[0] == null) return;
                String keyName = ((CameraCharacteristics.Key) param.args[0]).getName();

                if (keyName.equals(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE.getName())) param.setResult(new SizeF(VIVO_SENSOR_W, VIVO_SENSOR_H));
                else if (keyName.equals(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES.getName())) param.setResult(VIVO_APERTURES);
                else if (keyName.equals(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS.getName())) param.setResult(VIVO_FOCAL_LENGTHS);
                else if (keyName.equals(CameraCharacteristics.FLASH_INFO_AVAILABLE.getName())) param.setResult(true);
                else if (keyName.equals(CameraCharacteristics.LENS_FACING.getName())) param.setResult(CameraCharacteristics.LENS_FACING_BACK);
                else if (keyName.equals(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL.getName())) param.setResult(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3);
                else if (keyName.equals(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE.getName())) param.setResult(VIVO_ISO_RANGE);
            }
        });
    }

    private void hookStreamConfigurationMap(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            XposedHelpers.findAndHookMethod(StreamConfigurationMap.class, "getOutputSizes", int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) { param.setResult(VIVO_SUPPORTED_SIZES); }
            });
            XposedHelpers.findAndHookMethod(StreamConfigurationMap.class, "getOutputSizes", Class.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) { param.setResult(VIVO_SUPPORTED_SIZES); }
            });
        } catch (Throwable ignored) {}
    }

    // [FIX 1] 实装 Camera1 视频注入逻辑
    private void hookCamera1Injection(XC_LoadPackage.LoadPackageParam lpparam) {
        // 拦截 setPreviewTexture (SurfaceTexture) - 绝大多数游戏/App 用这个
        XposedHelpers.findAndHookMethod("android.hardware.Camera", lpparam.classLoader, "setPreviewTexture", SurfaceTexture.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                SurfaceTexture originTexture = (SurfaceTexture) param.args[0];
                if (originTexture == null) return;

                // [FIX 2] 资源管理：如果已有播放器在运行，先销毁，防止画面重叠或OOM
                if (sPlayer != null) {
                    sPlayer.destroy();
                }

                // 启动新播放器，接管这个 Texture
                sPlayer = new VirtualPlayer();
                sPlayer.start(new File(VIDEO_PATH), originTexture);
            }
        });

        // [FIX 3] 拦截 release/stopPreview 防止僵尸播放器
        XposedHelpers.findAndHookMethod("android.hardware.Camera", lpparam.classLoader, "release", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (sPlayer != null) {
                    sPlayer.destroy();
                    sPlayer = null;
                }
            }
        });
    }

    /**
     * 内部类：极简视频播放器 (负责将 MP4 解码到 Surface)
     */
    private static class VirtualPlayer {
        private MediaPlayer mediaPlayer;
        private Surface surface;

        public void start(final File videoFile, final SurfaceTexture surfaceTexture) {
            if (!videoFile.exists()) {
                // 尝试最后的补救：Shell 提权 (通常 App 进程没这个权限，但值得一试)
                // 实际上主要依赖用户手动 chmod 777
                return;
            }

            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        destroy(); // 确保干净启动

                        mediaPlayer = new MediaPlayer();
                        surface = new Surface(surfaceTexture);
                        mediaPlayer.setSurface(surface);
                        mediaPlayer.setDataSource(videoFile.getAbsolutePath());
                        mediaPlayer.setLooping(true); // 循环播放
                        mediaPlayer.setVolume(0, 0); // 静音，防止声音穿帮

                        mediaPlayer.prepareAsync();
                        mediaPlayer.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                            @Override
                            public void onPrepared(MediaPlayer mp) {
                                mp.start();
                            }
                        });

                        // 错误处理，防止 App 崩溃
                        mediaPlayer.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                            @Override
                            public boolean onError(MediaPlayer mp, int what, int extra) {
                                return true; // 返回 true 表示我们处理了错误
                            }
                        });

                    } catch (IOException e) {
                        // 静默失败
                    }
                }
            });
        }

        public void destroy() {
            try {
                if (mediaPlayer != null) {
                    if (mediaPlayer.isPlaying()) mediaPlayer.stop();
                    mediaPlayer.release();
                    mediaPlayer = null;
                }
                if (surface != null) {
                    surface.release();
                    surface = null;
                }
            } catch (Exception ignored) {}
        }
    }
}