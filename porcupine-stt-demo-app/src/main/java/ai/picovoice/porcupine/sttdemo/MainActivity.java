/*
    Copyright 2021 Picovoice Inc.

    You may not use this file except in compliance with the license. A copy of the license is
    located in the "LICENSE" file accompanying this source.

    Unless required by applicable law or agreed to in writing, software distributed under the
    License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either
    express or implied. See the License for the specific language governing permissions and
    limitations under the License.
*/

package ai.picovoice.porcupine.sttdemo;


import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Log;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.ToggleButton;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import ai.picovoice.porcupine.Porcupine;
import ai.picovoice.porcupine.PorcupineActivationException;
import ai.picovoice.porcupine.PorcupineActivationLimitException;
import ai.picovoice.porcupine.PorcupineActivationRefusedException;
import ai.picovoice.porcupine.PorcupineActivationThrottledException;
import ai.picovoice.porcupine.PorcupineException;
import ai.picovoice.porcupine.PorcupineInvalidArgumentException;
import ai.picovoice.porcupine.PorcupineManager;
import ai.picovoice.porcupine.PorcupineManagerCallback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

enum AppState {
    STOPPED,
    WAKEWORD,
    STT
}

public class MainActivity extends AppCompatActivity {
    private PorcupineManager porcupineManager = null;

    private static final String ACCESS_KEY = "Vo9ii0CIafLGsSI3C7LEIbuLdKhxzr+IJrosP6lTNi4EDef4hX17/g==";

    private final Porcupine.BuiltInKeyword defaultKeyword = Porcupine.BuiltInKeyword.COMPUTER;

    private TextView intentTextView;
    private ToggleButton recordButton;

    private SpeechRecognizer speechRecognizer;
    private Intent speechRecognizerIntent;

    private AppState currentState;

    private TextToSpeech textToSpeech;  // 新增TTS引擎

    private ExecutorService networkExecutor = new ThreadPoolExecutor(
            1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>()
    );
    private ExecutorService ttsExecutor = new ThreadPoolExecutor(
            1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>()
    );
    private StringBuilder aiResponseBuilder = new StringBuilder();
    private volatile boolean isProcessingAIResponse = false;
    private volatile boolean isTTSPlaying = false;
    private LinkedBlockingQueue<String> ttsQueue = new LinkedBlockingQueue<>();
    private Handler mainHandler = new Handler(Looper.getMainLooper());

    private StringBuilder sentenceBuffer = new StringBuilder(); // 用于累积句子
    private long lastTextReceivedTime = 0; // 记录上次收到文本的时间
    private static final int SENTENCE_TIMEOUT = 500; // 句子合并超时时间(ms)
    private static final int MAX_SENTENCE_LENGTH = 40; // 最大句子长度(字符)
    private void displayError(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private final PorcupineManagerCallback porcupineManagerCallback = new PorcupineManagerCallback() {
        @Override
        public void invoke(int keywordIndex) {
            runOnUiThread(() -> {
                intentTextView.setText("");
                try {
                    // need to stop porcupine manager before speechRecognizer can start listening.
                    porcupineManager.stop();
                } catch (PorcupineException e) {
                    displayError("Failed to stop Porcupine.");
                    return;
                }

                //需要在这增加一个ai语音，播放你好两个字
                playBeepSound();
// 短暂延迟后启动语音识别
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    try {
                        speechRecognizer.startListening(speechRecognizerIntent);
                        currentState = AppState.STT;
                    } catch (Exception e) {
                        displayError("启动语音识别失败: " + e.getMessage());
                        playback(1000); // 出错时恢复唤醒词监听
                    }
                }, 200); // 200毫秒延迟确保提示音播放完毕
            });
        }
    };

    // 播放提示音的方法
    private void playBeepSound() {
        if (isProcessingAIResponse || isTTSPlaying) return;
        try {
            // 使用系统通知音
            ToneGenerator toneGenerator = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80);
            toneGenerator.startTone(ToneGenerator.TONE_CDMA_ABBR_ALERT, 150); // 150毫秒的提示音
            new Handler(Looper.getMainLooper()).postDelayed(toneGenerator::release, 200); // 200毫秒后释放资源
        } catch (Exception e) {
            Log.e("MainActivity", "播放提示音失败", e);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        intentTextView = findViewById(R.id.intentView);
        recordButton = findViewById(R.id.record_button);

        // on android 11, RecognitionService has to be specifically added to android manifest.
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            displayError("Speech Recognition not available.");
        }

        speechRecognizerIntent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        speechRecognizerIntent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        speechRecognizerIntent.putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        speechRecognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault());

        try {
            porcupineManager = new PorcupineManager.Builder()
                    .setAccessKey(ACCESS_KEY)
                    .setKeyword(defaultKeyword)
                    .setSensitivity(0.7f)
                    .build(getApplicationContext(), porcupineManagerCallback);

        } catch (PorcupineInvalidArgumentException e) {
            onPorcupineInitError(e.getMessage());
        } catch (PorcupineActivationException e) {
            onPorcupineInitError("AccessKey activation error");
        } catch (PorcupineActivationLimitException e) {
            onPorcupineInitError("AccessKey reached its device limit");
        } catch (PorcupineActivationRefusedException e) {
            onPorcupineInitError("AccessKey refused");
        } catch (PorcupineActivationThrottledException e) {
            onPorcupineInitError("AccessKey has been throttled");
        } catch (PorcupineException e) {
            onPorcupineInitError("Failed to initialize Porcupine " + e.getMessage());
        }

        currentState = AppState.STOPPED;

        // 初始化TTS引擎
        textToSpeech = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                int result = textToSpeech.setLanguage(Locale.getDefault());
                if (result == TextToSpeech.LANG_MISSING_DATA ||
                        result == TextToSpeech.LANG_NOT_SUPPORTED) {
                    Log.e("TTS", "Language not supported");
                }
            } else {
                Log.e("TTS", "Initialization failed");
            }
        });

        // 设置TTS引擎参数（可选）
        textToSpeech.setPitch(1.0f);   // 稍高音调
        textToSpeech.setSpeechRate(1.1f); // 稍慢语速


// 使用更自然的语音引擎（如果可用）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            textToSpeech.setVoice(new Voice(
                    "zh-CN-language",
                    Locale.CHINESE,
                    Voice.QUALITY_HIGH,
                    Voice.LATENCY_NORMAL,
                    false,
                    null));
        }
    }

    private void onPorcupineInitError(final String errorMessage) {
        runOnUiThread(() -> {
            TextView errorText = findViewById(R.id.errorMessage);
            errorText.setText(errorMessage);
            errorText.setVisibility(View.VISIBLE);

            ToggleButton recordButton = findViewById(R.id.record_button);
            recordButton.setBackground(ContextCompat.getDrawable(
                    getApplicationContext(),
                    R.drawable.disabled_button_background));
            recordButton.setChecked(false);
            recordButton.setEnabled(false);
        });
    }

    @Override
    protected void onStop() {
        if (recordButton.isChecked()) {
            stopService();
            recordButton.toggle();
            speechRecognizer.destroy();
        }

        super.onStop();
    }

    private boolean hasRecordPermission() {
        return ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED;
    }

    private void requestRecordPermission() {
        ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.RECORD_AUDIO}, 0);
    }

    private void playback(int milliSeconds) {
        speechRecognizer.stopListening();
        currentState = AppState.WAKEWORD;

        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                if (currentState == AppState.WAKEWORD) {
                    try {
                        porcupineManager.start();
                    } catch (PorcupineException e) {
                        displayError("Failed to start porcupine.");
                    }
                    intentTextView.setTextColor(Color.WHITE);
                    intentTextView.setText("Listening for " + defaultKeyword + " ...");
                }
            }
        }, milliSeconds);
    }

    private void stopService() {
        if (porcupineManager != null) {
            try {
                porcupineManager.stop();
            } catch (PorcupineException e) {
                displayError("Failed to stop porcupine.");
            }
        }
        // 停止 TTS 播放
        if (textToSpeech != null && textToSpeech.isSpeaking()) {
            try {
                textToSpeech.stop();
            } catch (Exception e) {
                Log.e("TTS", "Failed to stop TTS", e);
            }
        }

        // 停止 TTS 播放线程
        if (ttsExecutor != null) {
            try {
                ttsExecutor.shutdownNow(); // 立即中断所有 TTS 任务
                networkExecutor.shutdownNow();
                ttsExecutor = new ThreadPoolExecutor(
                        1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>()
                );
                networkExecutor = new ThreadPoolExecutor(
                        1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>()
                );
            } catch (Exception e) {
                Log.e("TTS", "Failed to stop TTS executor", e);
            }
        }

        intentTextView.setText("");
        speechRecognizer.stopListening();
        speechRecognizer.destroy();
        currentState = AppState.STOPPED;
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode,
            @NonNull String[]
                    permissions,
            @NonNull int[] grantResults
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (grantResults.length == 0 || grantResults[0] == PackageManager.PERMISSION_DENIED) {
            onPorcupineInitError("Microphone permission is required for this demo");
        } else {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
            speechRecognizer.setRecognitionListener(new SpeechListener());
            playback(0);
        }
    }

    public void process(View view) {
        if (recordButton.isChecked()) {
            if (hasRecordPermission()) {
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
                speechRecognizer.setRecognitionListener(new SpeechListener());
                playback(0);
            } else {
                requestRecordPermission();
            }
        } else {
            stopService();
        }
    }

    @Override
    public void onDestroy() {
        if (networkExecutor != null) {
            networkExecutor.shutdownNow();
        }

        if (ttsExecutor != null) {
            ttsExecutor.shutdownNow();
        }

        if (textToSpeech != null) {
            textToSpeech.stop();
            textToSpeech.shutdown();
        }
        super.onDestroy();
    }

    // 新增：使用TTS播放文本并执行回调
    private void speakWithTTS(String text) {
        if (textToSpeech == null) {
            return;
        }


        // 播放前停止任何正在播放的语音
        if (textToSpeech.isSpeaking()) {
            textToSpeech.stop();
        }

        // 播放语音
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            textToSpeech.speak(text, TextToSpeech.QUEUE_ADD, null, "tts_utterance");
        } else {
            textToSpeech.speak(text, TextToSpeech.QUEUE_ADD, null);
        }

        // 简单等待确保播放开始
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // 计算文本大致的播放时间（毫秒）
    private long calculateSpeechDuration(String text) {
        // 假设平均语速：150词/分钟 ≈ 2.5词/秒
        // 平均每词5个字符（含空格）
        int wordCount = Math.max(1, text.split("\\s+").length);
        return (long) (wordCount / 2.5 * 1000);
    }



    // 查询 AI 的方法 - 使用流式处理
    private void queryAI(String query) {
        if (isProcessingAIResponse) {
            return; // 避免同时处理多个请求
        }

        isProcessingAIResponse = true;
        aiResponseBuilder.setLength(0); // 清空之前的回复
        ttsQueue.clear(); // 清空 TTS 队列

        networkExecutor.execute(() -> {
            try {

                JSONObject requestBody = new JSONObject();
                try {
                    // 基础参数
                    requestBody.put("model", "gpt_175B_0404");
                    requestBody.put("prompt", query);  // 用户输入的查询内容
                    requestBody.put("plugin", "Adaptive");
                    requestBody.put("displayPrompt", query);
                    requestBody.put("displayPromptType", 1);

                    // 嵌套 options 对象
                    JSONObject imageIntention = new JSONObject();
                    imageIntention.put("needIntentionModel", true);
                    imageIntention.put("backendUpdateFlag", 2);
                    imageIntention.put("intentionStatus", true);

                    JSONObject options = new JSONObject();
                    options.put("imageIntention", imageIntention);
                    requestBody.put("options", options);

                    // 多媒体数组（空数组）
                    requestBody.put("multimedia", new JSONArray());

                    // 固定参数
                    requestBody.put("agentId", "naQivTmsDa");
                    requestBody.put("supportHint", 1);
                    requestBody.put("extReportParams", JSONObject.NULL);  // 显式声明 null
                    requestBody.put("isAtomInput", false);
                    requestBody.put("version", "v2");
                    requestBody.put("chatModelId", "deep_seek_v3");

                    // 需要转义的 JSON 字符串参数
                    String extInfo = "{\"modelId\":\"deep_seek_v3\",\"subModelId\":\"\",\"supportFunctions\":{\"internetSearch\":\"closeInternetSearch\"}}";
                    requestBody.put("chatModelExtInfo", extInfo);

                    // 空数组参数
                    requestBody.put("applicationIdList", new JSONArray());

                    // 功能支持数组
                    JSONArray supportFunctions = new JSONArray();
                    supportFunctions.put("closeInternetSearch");
                    requestBody.put("supportFunctions", supportFunctions);

                } catch (JSONException e) {
                    e.printStackTrace();
                }

                OkHttpClient client = new OkHttpClient.Builder()
                        .readTimeout(30, TimeUnit.SECONDS) // 设置较长的超时时间
                        .build();

                Request request = new Request.Builder()
                        .url("https://yuanbao.tencent.com/api/chat/1859758a-1c39-4d37-8ce5-92a38edf70a0")
                        .post(RequestBody.create(
                                requestBody.toString(),
                                MediaType.parse("application/json")))
                        .header("Cookie","sensorsdata2015jssdkcross=%7B%22distinct_id%22%3A%22100023302585%22%2C%22first_id%22%3A%22194efdd090b1905-0ad2353c9c7ac48-f505725-2359296-194efdd090c1a31%22%2C%22props%22%3A%7B%22%24latest_traffic_source_type%22%3A%22%E8%87%AA%E7%84%B6%E6%90%9C%E7%B4%A2%E6%B5%81%E9%87%8F%22%7D%2C%22identities%22%3A%22eyIkaWRlbnRpdHlfY29va2llX2lkIjoiMTk0ZWZkZDA5MGIxOTA1LTBhZDIzNTNjOWM3YWM0OC1mNTA1NzI1LTIzNTkyOTYtMTk0ZWZkZDA5MGMxYTMxIiwiJGlkZW50aXR5X2xvZ2luX2lkIjoiMTAwMDIzMzAyNTg1In0%3D%22%2C%22history_login_id%22%3A%7B%22name%22%3A%22%24identity_login_id%22%2C%22value%22%3A%22100023302585%22%7D%2C%22%24device_id%22%3A%22194efdd090b1905-0ad2353c9c7ac48-f505725-2359296-194efdd090c1a31%22%7D; _qimei_uuid42=192160c3906100b200b14856e53bce813b63b0dc3e; _qimei_fingerprint=eb3d7de27e9db3690cafe60342b1ef3f; _qimei_i_3=60c86f85940e59dec7c5fc61098670e9a2bfa7f2140d0383e5892b0e279b7669646332943b89e29eacb1; _qimei_h38=527f6a4000b14856e53bce8102000005719216; _qimei_i_1=58dc4587975d06dd9093fe305bd672e4ffeba2a4175851d1e18729582493206c616332923980e0ddd088aee5; hy_user=197a63bc879048ab823f40ceb3c20131; hy_token=8tE8bq6InCxff5mUqQZfc9aGHP6NPD80Cr/k258SiLJ0SRKVmpnUylkLLyDfCVTFSxwtt32qb1K21rQM8ixQFvSmHCGxCBY9izs2HVhSGn+azXhA0kELiTsS8pkJcBmfLor0dAyRTdaL1BGz1FDsQBlGYZqtDRangLMISpWZxFA2i2VcMzr6JFbgJxSh0Lut8rAgiXYn9yPCuPGgU6ZQ/ULIF3dzylxKQX6EsqChwHtk9J/VuC/0w1z9HCLRWz58J4ItVYtAIca1JjomavzGqEL3SqIrsPCNx1Rn+w2Enf2Yliv9xg5azGOMDfzPVr2RQ19huiNuLCBcS+v5vpug/9+SqSTKCEKns1JW/b8zQGBvG3UZvNNa3F143amZv+NkNzbK9QO3+Mpbxvwf6kVhbMF1NH3UVL9A6vBpYlIsUJmiNYSaETRmfZ5zcpPIfINzR6RqMj6H93gbgKivuKRuvxr/olGVRdclFRFYbC637/irZRf9kg0/V2kwqYtDbwrmuxUjOU/nc8zh9irp2/jvKv2XSq5jVbd//LYYxKMmD0dXR9sdhsUreN8GAGz0S6DglOT78WzZ12i8BeP8ssBNDLxlPAPWU5uaOQwyn0zEV7I=; hy_source=web")
                        .build();

                Response response = client.newCall(request).execute();

                if (!response.isSuccessful()) {
                    mainHandler.post(() -> {
                        displayError("AI 请求失败: " + response.code());
                        playback(1000);
                    });
                    isProcessingAIResponse = false;
                    return;
                }

                // 处理流式响应
                processStreamResponse(response.body());

            } catch (Exception e) {
                mainHandler.post(() -> {
                    displayError("AI 请求异常: " + e.getMessage());
                    playback(1000);
                });
                isProcessingAIResponse = false;
            }
        });
    }

    // 处理流式响应
    private void processStreamResponse(ResponseBody body) throws IOException {
        InputStream inputStream = body.byteStream();
        BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream));
        String line;

        while ((line = reader.readLine()) != null) {
            if (line.isEmpty()) continue;

            try {
                if (!line.contains("data:")){
                    continue;
                }
                // 解析 JSON 响应
                JSONObject json = new JSONObject(line.replace("data:",""));
                String type = json.optString("type", "");
                String msg = json.optString("msg", "");

                if ("text".equals(type) && !msg.isEmpty()) {
                    // 添加到完整回复
                    aiResponseBuilder.append(msg);

                    // 更新 UI
                    mainHandler.post(() -> {
                        intentTextView.setTextColor(Color.WHITE);
                        intentTextView.setText("AI: " + aiResponseBuilder.toString());
                    });

                    // 添加到句子缓冲区
                    synchronized (sentenceBuffer) {
                        sentenceBuffer.append(msg);
                        lastTextReceivedTime = System.currentTimeMillis();

                        // 检查是否可以播放当前句子
                        checkAndPlaySentence();
                    }
//                    // 添加到 TTS 队列
//                    ttsQueue.offer(msg);
//
//                    // 如果 TTS 没有在播放，启动播放
//                    if (!isTTSPlaying) {
//                        startTTSPlayback();
//                    }
                }
            } catch (Exception e) {
                Log.e("AI", "解析AI响应失败: " + line, e);
            }
        }

        // 流处理结束时播放剩余内容
        synchronized (sentenceBuffer) {
            if (sentenceBuffer.length() > 0) {
                String finalSentence = sentenceBuffer.toString();
                ttsQueue.offer(finalSentence);
                sentenceBuffer.setLength(0);

                if (!isTTSPlaying) {
                    startTTSPlayback();
                }
            }
        }

        // 流处理完成
        reader.close();
        inputStream.close();
        body.close();

        // 等待 TTS 播放完成
        ttsExecutor.execute(() -> {
            while (!ttsQueue.isEmpty() || isTTSPlaying) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            // 所有处理完成后恢复监听
            mainHandler.post(() -> {
                isProcessingAIResponse = false;
                playback(3000);
            });
        });
    }

    // 检查并播放完整的句子
    private void checkAndPlaySentence() {
        // 检查句子是否完整（以标点符号结尾）
        boolean isCompleteSentence = sentenceBuffer.toString().matches(".*[。.？！?!…]$");

        // 检查是否达到最大长度
        boolean isTooLong = sentenceBuffer.length() > MAX_SENTENCE_LENGTH;

        // 检查是否超时
        boolean isTimeout = (System.currentTimeMillis() - lastTextReceivedTime) > SENTENCE_TIMEOUT;

        if (isCompleteSentence || isTooLong || isTimeout) {
            String sentenceToPlay = sentenceBuffer.toString();
            ttsQueue.offer(sentenceToPlay);
            sentenceBuffer.setLength(0);

            if (!isTTSPlaying) {
                startTTSPlayback();
            }
        }
    }


    // 启动 TTS 播放
    private void startTTSPlayback() {
        ttsExecutor.execute(() -> {
            isTTSPlaying = true;

            try {
                while (!ttsQueue.isEmpty()) {
                    String text = ttsQueue.poll();
                    if (text != null && !text.isEmpty()) {
                        speakWithTTS(text);

                        // 等待当前句子播放完成（不再按字符数计算）
                        while (textToSpeech.isSpeaking()) {
                            Thread.sleep(50);
                        }
                    }
                }
            } catch (Exception e) {
                Log.e("TTS", "TTS播放失败", e);
            } finally {
                isTTSPlaying = false;
            }
        });
    }

    private class SpeechListener implements RecognitionListener {
        @Override
        public void onReadyForSpeech(Bundle params) {
        }

        @Override
        public void onBeginningOfSpeech() {
        }

        @Override
        public void onRmsChanged(float rmsdB) {
        }

        @Override
        public void onBufferReceived(byte[] buffer) {
        }

        @Override
        public void onEndOfSpeech() {
        }

        @Override
        public void onError(int error) {
            switch (error) {
                case SpeechRecognizer.ERROR_AUDIO:
                    displayError("Error recording audio.");
                    break;
                case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                    displayError("Insufficient permissions.");
                    break;
                case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                case SpeechRecognizer.ERROR_NETWORK:
                    displayError("Network Error.");
                    break;
                case SpeechRecognizer.ERROR_NO_MATCH:
                    if (recordButton.isChecked()) {
                        displayError("No recognition result matched.");
                        playback(1000);
                    }
                    return;
                case SpeechRecognizer.ERROR_CLIENT:
                    return;
                case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                    displayError("Recognition service is busy.");
                    break;
                case SpeechRecognizer.ERROR_SERVER:
                    displayError("Server Error.");
                    break;
                case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                    displayError("No speech input.");
                    break;
                default:
                    displayError("Something wrong occurred.");
            }

            stopService();
            recordButton.toggle();
        }

        @Override
        public void onResults(Bundle results) {
            ArrayList<String> data = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            intentTextView.setTextColor(Color.WHITE);
            if (data != null && !data.isEmpty()) {
                final String recognizedText = data.get(0);
                mainHandler.post(() -> {
                    intentTextView.setTextColor(Color.WHITE);
                    intentTextView.setText("用户: " + recognizedText);
                });

                // 调用 AI 接口
                queryAI(recognizedText);
            } else {
                // 没有结果时直接恢复监听
                playback(1000);
            }
        }

        @Override
        public void onPartialResults(Bundle partialResults) {
            ArrayList<String> data = partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            intentTextView.setTextColor(Color.DKGRAY);
            intentTextView.setText(data.get(0));
        }

        @Override
        public void onEvent(int eventType, Bundle params) {
        }
    }
}
