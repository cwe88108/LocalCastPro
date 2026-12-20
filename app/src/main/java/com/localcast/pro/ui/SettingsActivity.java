package com.localcast.pro.ui;

import android.os.Bundle;
import android.os.Build;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.EditTextPreference;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.SwitchPreferenceCompat;

import com.localcast.pro.R;

/**
 * 设置界面
 * 
 * 视频设置：分辨率、帧率、码率
 * 音频设置：音频开关、音频质量
 * 网络设置：端口配置
 * 高级设置：强制硬件编解码、禁用B帧、I帧间隔、触控回传
 */
public class SettingsActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getSupportFragmentManager()
                .beginTransaction()
                .replace(android.R.id.content, new SettingsFragment())
                .commit();
    }

    public static class SettingsFragment extends PreferenceFragmentCompat {

        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            setPreferencesFromResource(R.xml.preferences, rootKey);

            // 视频设置
            ListPreference codecPref = findPreference("video_codec");
            if (codecPref != null) {
                codecPref.setOnPreferenceChangeListener((preference, newValue) -> {
                    preference.setSummary(getVideoCodecSummary((String) newValue));
                    return true;
                });
                codecPref.setSummary(getVideoCodecSummary(codecPref.getValue()));
            }

            ListPreference resolutionPref = findPreference("resolution");
            if (resolutionPref != null) {
                resolutionPref.setOnPreferenceChangeListener((preference, newValue) -> {
                    String value = (String) newValue;
                    preference.setSummary(getResolutionSummary(value));
                    return true;
                });
                resolutionPref.setSummary(
                        getResolutionSummary(resolutionPref.getValue()));
            }

            ListPreference fpsPref = findPreference("frame_rate");
            if (fpsPref != null) {
                fpsPref.setOnPreferenceChangeListener((preference, newValue) -> {
                    preference.setSummary(getFpsSummary((String) newValue));
                    return true;
                });
                fpsPref.setSummary(getFpsSummary(fpsPref.getValue()));
            }

            ListPreference bitratePref = findPreference("bitrate");
            if (bitratePref != null) {
                bitratePref.setOnPreferenceChangeListener((preference, newValue) -> {
                    preference.setSummary(getBitrateSummary((String) newValue));
                    return true;
                });
                bitratePref.setSummary(getBitrateSummary(bitratePref.getValue()));
            }

            // 音频设置
            SwitchPreferenceCompat audioPref = findPreference("audio_enabled");
            if (audioPref != null) {
                audioPref.setOnPreferenceChangeListener((preference, newValue) -> {
                    boolean enabled = (boolean) newValue;
                    Toast.makeText(getContext(),
                            "音频" + (enabled ? "已开启" : "已关闭"),
                            Toast.LENGTH_SHORT).show();
                    return true;
                });
            }
            
            // 音频模式设置
            ListPreference audioModePref = findPreference("audio_mode");
            if (audioModePref != null) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    audioModePref.setValue("microphone");
                    audioModePref.setSummary("Android 10 以下仅支持麦克风，无法采集设备播放声");
                    audioModePref.setEnabled(false);
                } else {
                    audioModePref.setOnPreferenceChangeListener((preference, newValue) -> {
                        String mode = (String) newValue;
                        String summary;
                        if ("microphone".equals(mode)) {
                            summary = "仅采集环境声音，不投送设备播放声";
                        } else {
                            summary = "投送设备播放声（Android 10+；受播放应用权限限制）";
                        }
                        preference.setSummary(summary);
                        androidx.preference.PreferenceManager.getDefaultSharedPreferences(requireContext())
                                .edit().putBoolean("audio_mode_user_selected", true).apply();

                        Toast.makeText(getContext(),
                                "音频模式: " + summary,
                                Toast.LENGTH_LONG).show();
                        return true;
                    });

                    // 设置初始摘要
                    String currentMode = audioModePref.getValue();
                    if ("microphone".equals(currentMode)) {
                        audioModePref.setSummary("仅采集环境声音，不投送设备播放声");
                    } else {
                        audioModePref.setSummary("投送设备播放声（Android 10+；受播放应用权限限制）");
                    }
                }
            }

            // 网络与高级设置
            EditTextPreference tcpPortPref = findPreference("tcp_port");
            if (tcpPortPref != null) {
                tcpPortPref.setSummary(getTcpPortSummary(tcpPortPref.getText()));
                tcpPortPref.setOnPreferenceChangeListener((preference, newValue) -> {
                    String raw = newValue != null ? newValue.toString().trim() : "";
                    try {
                        int port = Integer.parseInt(raw);
                        if (port < 1024 || port > 65535) {
                            Toast.makeText(getContext(), "端口范围需在 1024 ~ 65535 之间", Toast.LENGTH_SHORT).show();
                            return false;
                        }
                        preference.setSummary(getTcpPortSummary(String.valueOf(port)));
                        return true;
                    } catch (NumberFormatException e) {
                        Toast.makeText(getContext(), "请输入有效的端口号", Toast.LENGTH_SHORT).show();
                        return false;
                    }
                });
            }

            SwitchPreferenceCompat hwCodecPref = findPreference("force_hardware_codec");
            if (hwCodecPref != null) {
                hwCodecPref.setOnPreferenceChangeListener((preference, newValue) -> {
                    boolean enabled = (boolean) newValue;
                    if (!enabled) {
                        Toast.makeText(getContext(),
                                "关闭硬件编解码会显著增加延迟",
                                Toast.LENGTH_LONG).show();
                    }
                    return true;
                });
            }

            SwitchPreferenceCompat disableBFramesPref = findPreference("disable_b_frames");
            if (disableBFramesPref != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                disableBFramesPref.setEnabled(false);
                disableBFramesPref.setSummary("仅 Android 10 及以上系统支持配置该选项");
            }

            EditTextPreference iFramePref = findPreference("i_frame_interval");
            if (iFramePref != null) {
                iFramePref.setSummary(getIFrameSummary(iFramePref.getText()));
                iFramePref.setOnPreferenceChangeListener((preference, newValue) -> {
                    String raw = newValue != null ? newValue.toString().trim() : "";
                    try {
                        int sec = Integer.parseInt(raw);
                        if (sec < 1 || sec > 10) {
                            Toast.makeText(getContext(), "I帧间隔范围建议为 1 ~ 10 秒", Toast.LENGTH_SHORT).show();
                            return false;
                        }
                        preference.setSummary(getIFrameSummary(String.valueOf(sec)));
                        return true;
                    } catch (NumberFormatException e) {
                        Toast.makeText(getContext(), "请输入整数秒数（1 ~ 10）", Toast.LENGTH_SHORT).show();
                        return false;
                    }
                });
            }

            SwitchPreferenceCompat touchPref = findPreference("touch_feedback");
            if (touchPref != null) {
                touchPref.setChecked(false);
                touchPref.setEnabled(false);
                touchPref.setSummary("触控回传尚未实现，当前仅支持本地观看控制");
            }
        }

        private String getTcpPortSummary(String value) {
            String port = (value == null || value.trim().isEmpty()) ? "8889" : value.trim();
            return port + "（收发端需一致）";
        }

        private String getIFrameSummary(String value) {
            String sec = (value == null || value.trim().isEmpty()) ? "1" : value.trim();
            return sec + " 秒";
        }

        private String getVideoCodecSummary(String value) {
            if (value == null) return "自动（优先 H.265，不支持自动回退 H.264）";
            switch (value) {
                case "hevc": return "优先 H.265 / HEVC（低码率、避开老旧 H.264 驱动异常）";
                case "avc": return "强制 H.264 / AVC（传统兼容模式，收发端均可锁定）";
                case "auto":
                default: return "自动（优先 H.265，不支持或对端锁定时自动回退 H.264）";
            }
        }

        private String getResolutionSummary(String value) {
            switch (value) {
                case "auto": return "自动（高清匹配，不压扁竖屏）";
                case "native": return "原生分辨率（按投屏端实际分辨率传输）";
                case "360p": return "360p - 640x360";
                case "720p": return "720p - 1280x720";
                case "1080p": return "1080p - 1920x1080";
                case "1440p": return "1440p - 2560x1440";
                case "4k": return "4K - 3840x2160";
                default: return value;
            }
        }

        private String getBitrateSummary(String value) {
            switch (value) {
                case "auto": return "自动（推荐）";
                case "low": return "低 - 约1-2 Mbps";
                case "medium": return "中 - 约3-5 Mbps";
                case "high": return "高 - 约8-12 Mbps";
                case "extreme": return "极高 - 约15-30 Mbps";
                default: return value;
            }
        }

        private String getFpsSummary(String value) {
            switch (value) {
                case "30": return "30 fps（稳定，推荐）";
                case "60": return "60 fps（需要较好的 Wi-Fi 与硬件编码）";
                case "120": return "120 fps（实验性；系统采集通常会自动降至 60）";
                default: return value + " fps";
            }
        }
    }
}
