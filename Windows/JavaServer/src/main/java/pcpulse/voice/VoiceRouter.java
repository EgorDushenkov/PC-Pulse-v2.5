package pcpulse.voice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import pcpulse.system.InputController;
import pcpulse.worker.WorkerManager;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class VoiceRouter {
    private static final ObjectMapper mapper = new ObjectMapper();

    private static final Pattern VOL_NUM_PATTERN = Pattern.compile(
        "(?:громкость|звук|volume|vol)\\s*(?:на\\s*|до\\s*|to\\s*|set\\s*)?(\\d{1,3})\\s*(?:%|процент\\w*|percent)?"
    );
    private static final Pattern NUMBER_PERCENT_PATTERN = Pattern.compile(
        "(?:на\\s+|до\\s+|to\\s+|set\\s+)?(\\d{1,3})\\s*(?:%|процент\\w*|percent)?"
    );
    private static final Pattern LAUNCH_PATTERN = Pattern.compile(
        "^(?:пожалуйста\\s+)?(?:открой|открыть|запусти|запустить|включи|open|launch|start)\\s+(.+)$"
    );
    private static final Pattern COMPOUND_PATTERN = Pattern.compile(
        ".+\\s+(?:и|а также|затем|потом|and|then)\\s+(?:сделай|поставь|включи|выключи|открой|запусти|убавь|прибавь|перемотай|нажми|закрой|сверни|разверни|громкость|тише|громче|пауза|set|make|open|turn|volume|mute|play|pause|close).+"
    );

    // Known app aliases -> candidate process names (lowercase)
    private static final Map<String, String[]> APP_AUDIO_ALIASES = new LinkedHashMap<>();
    static {
        APP_AUDIO_ALIASES.put("яндекс музык", new String[]{"yandexmusic.exe", "yandex.music.exe", "яндекс музыка.exe", "browser.exe"});
        APP_AUDIO_ALIASES.put("yandex music", new String[]{"yandexmusic.exe", "yandex.music.exe", "browser.exe"});
        APP_AUDIO_ALIASES.put("яндекс браузер", new String[]{"browser.exe"});
        APP_AUDIO_ALIASES.put("yandex browser", new String[]{"browser.exe"});
        APP_AUDIO_ALIASES.put("хром", new String[]{"chrome.exe"});
        APP_AUDIO_ALIASES.put("chrome", new String[]{"chrome.exe"});
        APP_AUDIO_ALIASES.put("дискорд", new String[]{"discord.exe"});
        APP_AUDIO_ALIASES.put("discord", new String[]{"discord.exe"});
        APP_AUDIO_ALIASES.put("спотифай", new String[]{"spotify.exe"});
        APP_AUDIO_ALIASES.put("spotify", new String[]{"spotify.exe"});
        APP_AUDIO_ALIASES.put("телеграм", new String[]{"telegram.exe"});
        APP_AUDIO_ALIASES.put("телегу", new String[]{"telegram.exe"});
        APP_AUDIO_ALIASES.put("telegram", new String[]{"telegram.exe"});
        APP_AUDIO_ALIASES.put("файрфокс", new String[]{"firefox.exe"});
        APP_AUDIO_ALIASES.put("firefox", new String[]{"firefox.exe"});
        APP_AUDIO_ALIASES.put("эдж", new String[]{"msedge.exe"});
        APP_AUDIO_ALIASES.put("edge", new String[]{"msedge.exe"});
        APP_AUDIO_ALIASES.put("опера", new String[]{"opera.exe"});
        APP_AUDIO_ALIASES.put("opera", new String[]{"opera.exe"});
        APP_AUDIO_ALIASES.put("стим", new String[]{"steam.exe", "steamwebhelper.exe"});
        APP_AUDIO_ALIASES.put("steam", new String[]{"steam.exe", "steamwebhelper.exe"});
        APP_AUDIO_ALIASES.put("влк", new String[]{"vlc.exe"});
        APP_AUDIO_ALIASES.put("vlc", new String[]{"vlc.exe"});
        APP_AUDIO_ALIASES.put("музык", new String[]{"yandexmusic.exe", "spotify.exe", "music.ui.exe"});
        APP_AUDIO_ALIASES.put("браузер", new String[]{"chrome.exe", "browser.exe", "msedge.exe", "firefox.exe", "opera.exe"});
        APP_AUDIO_ALIASES.put("browser", new String[]{"chrome.exe", "browser.exe", "msedge.exe", "firefox.exe", "opera.exe"});
        APP_AUDIO_ALIASES.put("кс", new String[]{"cs2.exe", "csgo.exe"});
        APP_AUDIO_ALIASES.put("дота", new String[]{"dota2.exe"});
        APP_AUDIO_ALIASES.put("dota", new String[]{"dota2.exe"});
        APP_AUDIO_ALIASES.put("майнкрафт", new String[]{"javaw.exe", "minecraft.windows.exe"});
        APP_AUDIO_ALIASES.put("minecraft", new String[]{"javaw.exe", "minecraft.windows.exe"});
    }

    private final WorkerManager worker;
    private final InputController input;
    private final File aiConfigFile;
    private final HttpClient httpClient;
    private final ExecutorService aiExecutor;

    public VoiceRouter(WorkerManager worker, InputController input) {
        this.worker = worker;
        this.input = input;
        File dir = new File(System.getProperty("user.home"), ".pcpulse");
        this.aiConfigFile = new File(dir, "ai_config.json");
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
        this.aiExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "VoiceTier2AI");
            t.setDaemon(true);
            return t;
        });
    }

    public void handleCommand(JsonNode cmd, Consumer<String> responder) {
        long startNs = System.nanoTime();
        String rawText = cmd.path("text").asText("").trim();
        String lang = cmd.path("lang").asText("ru").toLowerCase(Locale.ROOT);
        boolean aiEnabled = cmd.has("ai_enabled") ? cmd.get("ai_enabled").asBoolean(true) : true;
        long tClient = cmd.path("t_client").asLong(0L);

        if (rawText.isEmpty()) {
            sendResult(responder, 1, startNs, "unmatched", "none",
                lang.equals("en") ? "Empty voice command" : "Пустая голосовая команда", tClient);
            return;
        }

        // If command is clearly compound (2+ actions joined by "и"/"and"/"затем"), route straight to Tier 2 AI
        String normLower = rawText.toLowerCase(Locale.ROOT).replaceAll("[.,!?]+$", "").trim();
        boolean isCompound = aiEnabled && COMPOUND_PATTERN.matcher(normLower).matches();

        // --- TIER 1: Fast Local Intent Router (<5 ms) ---
        if (!isCompound) {
            Tier1Match match = matchTier1(normLower, lang);
            if (match != null) {
                sendResult(responder, 1, startNs, "ok", match.action, match.reply, tClient);
                return;
            }
        }

        // --- TIER 2: Pluggable AI Gateway (Async, non-blocking) ---
        if (!aiEnabled) {
            sendResult(responder, 1, startNs, "unmatched", "none",
                lang.equals("en") ? "Command not recognized" : "Команда не распознана", tClient);
            return;
        }

        aiExecutor.submit(() -> handleTier2(rawText, lang, tClient, startNs, responder));
    }

    private Tier1Match matchTier1(String text, String lang) {
        boolean en = "en".equals(lang);

        // 1. Microphone controls (checked before generic mute/volume)
        if (text.matches(".*(выключи|отключи|заглуши|замуть|убери)\\s+микрофон.*")
            || text.matches(".*(mute|disable|turn off)\\s+(the\\s+)?mic(rophone)?.*")) {
            sendWorkerJson("mute_mic", "mute", 1);
            return new Tier1Match("mute_mic", en ? "Microphone muted" : "Микрофон выключен");
        }
        if (text.matches(".*(включи|размуть|верни)\\s+микрофон.*")
            || text.matches(".*(unmute|enable|turn on)\\s+(the\\s+)?mic(rophone)?.*")) {
            sendWorkerJson("mute_mic", "mute", 0);
            return new Tier1Match("unmute_mic", en ? "Microphone unmuted" : "Микрофон включён");
        }

        // 2. Per-application volume controls (checked BEFORE global volume!)
        Tier1Match appVolMatch = matchAppVolume(text, en);
        if (appVolMatch != null) {
            return appVolMatch;
        }

        // 3. Global volume controls
        Matcher volMatcher = VOL_NUM_PATTERN.matcher(text);
        if (volMatcher.find()) {
            int vol = Math.max(0, Math.min(100, Integer.parseInt(volMatcher.group(1))));
            sendWorkerJson("set_volume", "vol", vol);
            return new Tier1Match("set_volume:" + vol,
                en ? ("Volume set to " + vol + "%") : ("Громкость: " + vol + "%"));
        }
        if (text.matches(".*(выключи звук|без звука|заглуши звук|отключи звук|^мут$|^mute$|mute\\s+(audio|sound)|silence).*")) {
            sendWorkerJson("set_volume", "vol", 0);
            return new Tier1Match("mute_volume", en ? "Sound muted" : "Звук выключен");
        }
        if (text.matches(".*(включи звук|верни звук|^unmute$|unmute\\s+(audio|sound)).*")) {
            int cur = worker.getLatestState().path("volume").asInt(0);
            int target = cur <= 5 ? 50 : cur;
            sendWorkerJson("set_volume", "vol", target);
            return new Tier1Match("unmute_volume", en ? ("Sound on (" + target + "%)") : ("Звук включён (" + target + "%)"));
        }
        if (text.matches(".*(сильно|намного|гораздо|резко)\\s+(тише|потише|убавь(\\s+звук)?).*")
            || text.matches(".*(much|way)\\s+(quieter|softer|lower).*")) {
            int cur = worker.getLatestState().path("volume").asInt(50);
            int target = Math.max(0, cur - 25);
            sendWorkerJson("set_volume", "vol", target);
            return new Tier1Match("volume_down_big:" + target,
                en ? ("Volume down to " + target + "%") : ("Сильно тише: " + target + "%"));
        }
        if (text.matches(".*(сильно|намного|гораздо|резко)\\s+(громче|погромче|прибавь(\\s+звук)?).*")
            || text.matches(".*(much|way)\\s+(louder|higher).*")) {
            int cur = worker.getLatestState().path("volume").asInt(50);
            int target = Math.min(100, cur + 25);
            sendWorkerJson("set_volume", "vol", target);
            return new Tier1Match("volume_up_big:" + target,
                en ? ("Volume up to " + target + "%") : ("Сильно громче: " + target + "%"));
        }
        if (text.matches(".*(тише|потише|убавь звук|уменьши звук|quieter|volume down|lower volume|softer).*")) {
            int cur = worker.getLatestState().path("volume").asInt(50);
            int target = Math.max(0, cur - 10);
            sendWorkerJson("set_volume", "vol", target);
            return new Tier1Match("volume_down:" + target,
                en ? ("Volume down to " + target + "%") : ("Тише: " + target + "%"));
        }
        if (text.matches(".*(громче|погромче|прибавь звук|увеличь звук|louder|volume up|raise volume).*")) {
            int cur = worker.getLatestState().path("volume").asInt(50);
            int target = Math.min(100, cur + 10);
            sendWorkerJson("set_volume", "vol", target);
            return new Tier1Match("volume_up:" + target,
                en ? ("Volume up to " + target + "%") : ("Громче: " + target + "%"));
        }

        // 4. Media & Video controls
        if (text.matches(".*(на\\s+10\\s+секунд\\s+(вперед|вперёд)|(вперед|вперёд)\\s+на\\s+10\\s+секунд|10\\s+sec(onds?)?\\s+forward|forward\\s+10\\s+sec(onds?)?).*")) {
            input.pressKeys(List.of("l"));
            return new Tier1Match("media_seek_10s_forward", en ? "Forward 10s" : "Вперёд на 10 сек");
        }
        if (text.matches(".*(на\\s+10\\s+секунд\\s+назад|назад\\s+на\\s+10\\s+секунд|10\\s+sec(onds?)?\\s+back(ward)?|back\\s+10\\s+sec(onds?)?).*")) {
            input.pressKeys(List.of("j"));
            return new Tier1Match("media_seek_10s_back", en ? "Back 10s" : "Назад на 10 сек");
        }
        if (text.matches(".*(перемотай|мотай)\\s+(вперед|вперёд).*")
            || text.matches(".*(seek|skip|fast)\\s+forward.*")) {
            input.pressKeys(List.of("right"));
            return new Tier1Match("media_seek_forward", en ? "Seeking forward" : "Перемотка вперёд");
        }
        if (text.matches(".*(перемотай|мотай)\\s+назад.*")
            || text.matches(".*((seek|skip)\\s+(back|backward)|rewind).*")) {
            input.pressKeys(List.of("left"));
            return new Tier1Match("media_seek_back", en ? "Seeking backward" : "Перемотка назад");
        }
        if (text.matches(".*(полный экран|во весь экран|разверни видео|на весь экран видео|fullscreen|full screen).*")) {
            input.pressKeys(List.of("f"));
            return new Tier1Match("video_fullscreen", en ? "Fullscreen toggled" : "Полный экран");
        }
        if (text.matches(".*(субтитры|включи субтитры|выключи субтитры|subtitles|captions).*")) {
            input.pressKeys(List.of("c"));
            return new Tier1Match("video_subtitles", en ? "Subtitles toggled" : "Субтитры переключены");
        }
        if (text.matches("^(стоп|останови|останови воспроизведение|stop|stop media|stop music)$")) {
            input.pressKeys(List.of("media_stop"));
            return new Tier1Match("media_stop", en ? "Playback stopped" : "Воспроизведение остановлено");
        }
        if (text.matches(".*(следующий|следующая|след трек|переключи трек|next(\\s+track|\\s+song)?).*")
            || text.equals("дальше") || text.equals("вперед") || text.equals("вперёд")) {
            input.pressKeys(List.of("media_next"));
            return new Tier1Match("media_next", en ? "Next track" : "Следующий трек");
        }
        if (text.matches(".*(предыдущий|предыдущая|пред трек|прошлый трек|previous(\\s+track|\\s+song)?|prev(\\s+track)?).*")
            || text.equals("назад")) {
            input.pressKeys(List.of("media_prev"));
            return new Tier1Match("media_prev", en ? "Previous track" : "Предыдущий трек");
        }
        if (text.matches(".*(пауза|поставь на паузу|плей|продолжи|воспроизведи|играй|play|pause|resume).*")) {
            input.pressKeys(List.of("media_play_pause"));
            return new Tier1Match("media_play_pause", en ? "Play / Pause toggled" : "Пауза / Воспроизведение");
        }

        // 5. Windows, Browser & System controls
        if (text.matches(".*(рабочий стол|покажи рабочий стол|сверни все окна|сверни всё|show desktop|^desktop$).*")) {
            input.pressKeys(List.of("win", "d"));
            return new Tier1Match("show_desktop", en ? "Showing desktop" : "Рабочий стол");
        }
        if (text.matches(".*(сверни|свернуть)\\s*(окно)?.*")
            || text.matches(".*minimize(\\s+window)?.*")) {
            ObjectNode cmd = mapper.createObjectNode();
            cmd.put("action", "minimize_app");
            worker.sendCommand(cmd.toString());
            return new Tier1Match("minimize_app", en ? "Window minimized" : "Окно свёрнуто");
        }
        if (text.matches(".*(разверни|развернуть)\\s*(окно)?.*")
            || text.matches(".*maximize(\\s+window)?.*")) {
            input.pressKeys(List.of("win", "up"));
            return new Tier1Match("maximize_window", en ? "Window maximized" : "Окно развёрнуто");
        }
        if (text.matches(".*(закрой|закрыть)\\s+вкладку.*")
            || text.matches(".*close\\s+tab.*")) {
            input.pressKeys(List.of("ctrl", "w"));
            return new Tier1Match("close_tab", en ? "Tab closed" : "Вкладка закрыта");
        }
        if (text.matches(".*(новая вкладка|открой вкладку|создай вкладку|new tab).*")) {
            input.pressKeys(List.of("ctrl", "t"));
            return new Tier1Match("new_tab", en ? "New tab opened" : "Новая вкладка");
        }
        if (text.matches(".*(обнови страницу|перезагрузи страницу|^обнови$|refresh(\\s+page)?|reload(\\s+page)?).*")) {
            input.pressKeys(List.of("f5"));
            return new Tier1Match("refresh_page", en ? "Page refreshed" : "Страница обновлена");
        }
        if (text.matches(".*(закрой|закрыть)\\s+(окно|приложение|программу).*")
            || text.matches(".*close\\s+(window|app).*")) {
            input.pressKeys(List.of("alt", "f4"));
            return new Tier1Match("close_window", en ? "Window closed" : "Окно закрыто");
        }
        if (text.matches(".*(переключи окно|другое окно|альт таб|switch window|alt tab).*")) {
            input.pressKeys(List.of("alt", "tab"));
            return new Tier1Match("switch_window", en ? "Switched window" : "Окно переключено");
        }
        if (text.matches(".*(заблокируй(\\s+(комп|компьютер|пк|экран))?|блокировка|lock\\s*(pc|computer|screen)?).*")) {
            input.pressKeys(List.of("win", "l"));
            return new Tier1Match("lock_pc", en ? "PC locked" : "Компьютер заблокирован");
        }
        if (text.matches("^(копируй|скопируй|копировать|copy)$")) {
            input.pressKeys(List.of("ctrl", "c"));
            return new Tier1Match("copy", en ? "Copied" : "Скопировано");
        }
        if (text.matches("^(вставь|вставить|paste)$")) {
            input.pressKeys(List.of("ctrl", "v"));
            return new Tier1Match("paste", en ? "Pasted" : "Вставлено");
        }
        if (text.matches("^(отмени|отмена|отменить|undo)$")) {
            input.pressKeys(List.of("ctrl", "z"));
            return new Tier1Match("undo", en ? "Undone" : "Отменено");
        }
        if (text.matches("^(сохрани|сохранить|save)$")) {
            input.pressKeys(List.of("ctrl", "s"));
            return new Tier1Match("save", en ? "Saved" : "Сохранено");
        }
        if (text.matches(".*(скриншот|снимок экрана|сделай скрин|screenshot).*")) {
            input.pressKeys(List.of("win", "printscreen"));
            return new Tier1Match("screenshot", en ? "Screenshot captured" : "Скриншот сохранён");
        }
        if (text.matches(".*(диспетчер задач|task manager).*")) {
            input.pressKeys(List.of("ctrl", "shift", "esc"));
            return new Tier1Match("task_manager", en ? "Task Manager opened" : "Открыт диспетчер задач");
        }
        if (text.matches(".*(спящий режим|усыпи|переведи в сон|^сон$|sleep(\\s+pc|\\s+computer)?).*")) {
            ObjectNode cmd = mapper.createObjectNode();
            cmd.put("action", "sleep");
            worker.sendCommand(cmd.toString());
            return new Tier1Match("sleep", en ? "Putting PC to sleep" : "Перевод ПК в спящий режим");
        }
        if (text.matches(".*(выключи\\s+(комп|компьютер|пк)|shutdown(\\s+pc|\\s+computer)?).*")) {
            ObjectNode cmd = mapper.createObjectNode();
            cmd.put("action", "shutdown");
            worker.sendCommand(cmd.toString());
            return new Tier1Match("shutdown", en ? "Shutting down PC" : "Выключение ПК");
        }
        if (text.matches(".*(перезагрузи\\s*(комп|компьютер|пк)|перезагрузка|restart(\\s+pc|\\s+computer)?).*")) {
            ObjectNode cmd = mapper.createObjectNode();
            cmd.put("action", "restart");
            worker.sendCommand(cmd.toString());
            return new Tier1Match("restart", en ? "Restarting PC" : "Перезагрузка ПК");
        }

        // 6. Launch popular applications & websites
        Matcher launchMatcher = LAUNCH_PATTERN.matcher(text);
        if (launchMatcher.find()) {
            String target = launchMatcher.group(1).trim();
            String[] resolved = resolveAppLaunch(target);
            if (resolved != null) {
                ObjectNode cmd = mapper.createObjectNode();
                cmd.put("action", "run");
                cmd.put("path", resolved[0]);
                worker.sendCommand(cmd.toString());
                return new Tier1Match("run:" + resolved[1],
                    en ? ("Opening " + resolved[1]) : ("Открываю " + resolved[1]));
            }
        }

        return null;
    }

    /**
     * Matches per-application volume commands like:
     * "яндекс музыку тише", "хром на 20%", "дискорд на 50%", "спотифай громче", "chrome volume 40", "mute discord"
     */
    private Tier1Match matchAppVolume(String text, boolean en) {
        boolean hasVolIntent =
            text.matches(".*(тише|потише|громче|погромче|убавь|прибавь|заглуши|выключи звук|включи звук|quieter|louder|mute|unmute|volume|vol).*")
            || text.matches(".*\\b(?:на|до|to)?\\s*\\d{1,3}\\s*(?:%|процент\\w*|percent)?$");

        if (!hasVolIntent) return null;

        // Avoid catching plain global volume commands with no app name
        if (text.matches("^(громкость|звук|volume|vol)\\s*(на\\s*|до\\s*|to\\s*)?\\d{1,3}\\s*(%|процент\\w*|percent)?$")) {
            return null;
        }

        ObjectNode state = worker.getLatestState();
        MatchedAudioApp matched = findTargetAudioApp(text, state);
        if (matched == null) return null;

        int curVol = matched.currentVol >= 0 ? matched.currentVol : 50;
        int targetVol;
        String actionTag;

        if (text.matches(".*(выключи звук|заглуши|замуть|\\bmute\\b).*")) {
            targetVol = 0;
            actionTag = "mute";
        } else if (text.matches(".*(включи звук|верни звук|размуть|\\bunmute\\b).*")) {
            targetVol = curVol <= 5 ? 80 : curVol;
            actionTag = "unmute";
        } else if (text.matches(".*(сильно|намного|гораздо|much|way)\\s+(тише|потише|quieter|softer).*")) {
            targetVol = Math.max(0, curVol - 25);
            actionTag = "down_big";
        } else if (text.matches(".*(сильно|намного|гораздо|much|way)\\s+(громче|погромче|louder).*")) {
            targetVol = Math.min(100, curVol + 25);
            actionTag = "up_big";
        } else if (text.matches(".*(тише|потише|убавь|уменьши|quieter|softer|lower|down).*")) {
            targetVol = Math.max(0, curVol - 15);
            actionTag = "down";
        } else if (text.matches(".*(громче|погромче|прибавь|увеличь|louder|higher|up).*")) {
            targetVol = Math.min(100, curVol + 15);
            actionTag = "up";
        } else {
            Matcher numM = NUMBER_PERCENT_PATTERN.matcher(text);
            if (!numM.find()) return null;
            targetVol = Math.max(0, Math.min(100, Integer.parseInt(numM.group(1))));
            actionTag = "set";
        }

        sendAppVolumeToWorker(matched.processName, targetVol);
        String reply = en
            ? (matched.displayName + " volume: " + targetVol + "%")
            : (matched.displayName + ": громкость " + targetVol + "%");
        return new Tier1Match("set_app_volume:" + matched.processName + ":" + actionTag + ":" + targetVol, reply);
    }

    private MatchedAudioApp findTargetAudioApp(String text, ObjectNode state) {
        JsonNode sessions = state.path("audio_sessions");
        JsonNode running = state.path("running_apps");

        // 1. Check known RU/EN aliases
        for (Map.Entry<String, String[]> entry : APP_AUDIO_ALIASES.entrySet()) {
            String alias = entry.getKey();
            if (text.contains(alias)) {
                String[] candidates = entry.getValue();
                // Prefer active audio session match
                if (sessions.isArray()) {
                    for (String cand : candidates) {
                        for (JsonNode s : sessions) {
                            String sName = s.path("name").asText("").toLowerCase(Locale.ROOT);
                            if (sName.equals(cand) || sName.contains(cand.replace(".exe", ""))) {
                                return new MatchedAudioApp(s.path("name").asText(), cleanDisplayName(s.path("name").asText()), s.path("volume").asInt(50));
                            }
                        }
                    }
                }
                // Fallback: running_apps match
                if (running.isArray()) {
                    for (String cand : candidates) {
                        for (JsonNode r : running) {
                            String rName = r.asText("").toLowerCase(Locale.ROOT);
                            if (rName.equals(cand)) {
                                return new MatchedAudioApp(rName, cleanDisplayName(rName), 50);
                            }
                        }
                    }
                }
                // Fallback: first candidate
                return new MatchedAudioApp(candidates[0], cleanDisplayName(candidates[0]), 50);
            }
        }

        // 2. Dynamic match directly against active audio_sessions process names
        if (sessions.isArray()) {
            for (JsonNode s : sessions) {
                String rawName = s.path("name").asText("");
                String base = rawName.toLowerCase(Locale.ROOT).replace(".exe", "");
                if (base.length() >= 3 && text.contains(base)) {
                    return new MatchedAudioApp(rawName, cleanDisplayName(rawName), s.path("volume").asInt(50));
                }
            }
        }
        return null;
    }

    private String resolveProcessForAiApp(String appQuery) {
        if (appQuery == null || appQuery.isBlank()) return "";
        String q = appQuery.trim().toLowerCase(Locale.ROOT);
        ObjectNode state = worker.getLatestState();
        JsonNode sessions = state.path("audio_sessions");

        // Exact or substring match in audio_sessions
        if (sessions.isArray()) {
            for (JsonNode s : sessions) {
                String sName = s.path("name").asText("");
                String sLow = sName.toLowerCase(Locale.ROOT);
                if (sLow.equals(q) || sLow.equals(q + ".exe") || sLow.contains(q.replace(".exe", ""))) {
                    return sName;
                }
            }
        }
        // Alias lookup
        MatchedAudioApp m = findTargetAudioApp(q, state);
        if (m != null) return m.processName;
        return q.endsWith(".exe") ? q : (q + ".exe");
    }

    private String cleanDisplayName(String procName) {
        String s = procName.replace(".exe", "").replace(".EXE", "");
        if (s.isEmpty()) return procName;
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private String[] resolveAppLaunch(String target) {
        // Sites first (more specific than browsers)
        if (target.contains("ютуб") || target.contains("youtube")) {
            return new String[]{"https://youtube.com", "YouTube"};
        }
        if (target.contains("кинопоиск") || target.contains("kinopoisk")) {
            return new String[]{"https://hd.kinopoisk.ru", "Кинопоиск"};
        }
        if (target.contains("яндекс музык") || target.contains("yandex music")) {
            return new String[]{"https://music.yandex.ru", "Яндекс Музыка"};
        }
        if (target.contains("твич") || target.contains("twitch")) {
            return new String[]{"https://twitch.tv", "Twitch"};
        }
        if (target.contains("вконтакте") || target.equals("вк") || target.equals("vk") || target.contains("vk.com")) {
            return new String[]{"https://vk.com", "VK"};
        }
        if (target.contains("гитхаб") || target.contains("github")) {
            return new String[]{"https://github.com", "GitHub"};
        }

        // Browsers
        if (target.contains("яндекс браузер") || target.contains("яндекс") || target.contains("yandex")) {
            return new String[]{"browser.exe", "Яндекс Браузер"};
        }
        if (target.contains("эдж") || target.contains("edge")) {
            return new String[]{"msedge.exe", "Edge"};
        }
        if (target.contains("файрфокс") || target.contains("firefox") || target.contains("лису")) {
            return new String[]{"firefox.exe", "Firefox"};
        }
        if (target.contains("хром") || target.contains("chrome") || target.contains("браузер") || target.contains("browser")) {
            return new String[]{"chrome.exe", "Chrome"};
        }

        // Desktop Apps
        if (target.contains("телеграм") || target.contains("телегу") || target.contains("telegram") || target.equals("тг") || target.equals("tg")) {
            return new String[]{"tg://", "Telegram"};
        }
        if (target.contains("дискорд") || target.contains("discord")) {
            return new String[]{"discord://", "Discord"};
        }
        if (target.contains("стим") || target.contains("steam")) {
            return new String[]{"steam://", "Steam"};
        }
        if (target.contains("vs code") || target.contains("vscode") || target.contains("вс код") || target.contains("вижуал студио код") || target.equals("код") || target.equals("code")) {
            return new String[]{"code", "VS Code"};
        }
        if (target.contains("проводник") || target.contains("explorer") || target.contains("файлы")) {
            return new String[]{"explorer.exe", "Проводник"};
        }
        if (target.contains("блокнот") || target.contains("notepad")) {
            return new String[]{"notepad.exe", "Блокнот"};
        }
        if (target.contains("калькулятор") || target.contains("calc")) {
            return new String[]{"calc.exe", "Калькулятор"};
        }
        if (target.contains("настройки") || target.contains("параметры") || target.contains("settings")) {
            return new String[]{"ms-settings:", "Настройки"};
        }
        if (target.contains("терминал") || target.contains("консоль") || target.equals("cmd") || target.contains("terminal")) {
            return new String[]{"cmd.exe", "Терминал"};
        }
        if (target.contains("диспетчер") || target.contains("task manager")) {
            return new String[]{"taskmgr.exe", "Диспетчер задач"};
        }
        return null;
    }

    private void handleTier2(String rawText, String lang, long tClient, long startNs, Consumer<String> responder) {
        try {
            if (!aiConfigFile.exists()) {
                sendResult(responder, 1, startNs, "unmatched", "none",
                    "Команда не распознана (Tier 2 AI не настроен в ~/.pcpulse/ai_config.json)", tClient);
                return;
            }

            JsonNode cfg = mapper.readTree(aiConfigFile);
            boolean enabled = cfg.path("enabled").asBoolean(false);
            String apiUrl = cfg.path("api_url").asText("").trim();
            String apiKey = cfg.path("api_key").asText("").trim();
            String model = cfg.path("model").asText("gemini-4-hydrogen-low").trim();

            if (!enabled || apiUrl.isEmpty() || apiKey.isEmpty()) {
                sendResult(responder, 1, startNs, "unmatched", "none",
                    "Команда не распознана (Tier 2 AI не настроен в ~/.pcpulse/ai_config.json)", tClient);
                return;
            }

            String endpoint = apiUrl.endsWith("/chat/completions")
                ? apiUrl
                : (apiUrl.endsWith("/") ? apiUrl + "chat/completions" : apiUrl + "/chat/completions");

            ObjectNode latestState = worker.getLatestState();
            String activeApp = latestState.path("active_app").asText("unknown");

            String systemPrompt = "Active Windows app: " + activeApp + ", user language: " + lang + ".";

            ObjectNode body = mapper.createObjectNode();
            body.put("model", model);
            body.put("temperature", 0.2);
            ArrayNode messages = body.putArray("messages");
            messages.addObject().put("role", "system").put("content", systemPrompt);
            messages.addObject().put("role", "user").put("content", rawText);

            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(125))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                sendResult(responder, 2, startNs, "error", "none",
                    "Ошибка Tier 2 AI (HTTP " + resp.statusCode() + ")", tClient);
                return;
            }

            JsonNode respJson = mapper.readTree(resp.body());
            String content = respJson.path("choices").path(0).path("message").path("content").asText("").trim();
            if (content.isEmpty()) {
                sendResult(responder, 2, startNs, "error", "none",
                    "Пустой ответ от ELAY Agent", tClient);
                return;
            }

            // If the agent happens to return a legacy JSON action plan {"actions":[...], "reply":"..."}, execute it
            String stripped = stripCodeFences(content);
            if (stripped.startsWith("{") && stripped.endsWith("}")) {
                try {
                    JsonNode aiPlan = mapper.readTree(stripped);
                    if (aiPlan.isObject() && aiPlan.has("actions") && aiPlan.get("actions").isArray()) {
                        String reply = aiPlan.path("reply").asText("Выполнено").trim();
                        List<String> executed = new ArrayList<>();
                        for (JsonNode act : aiPlan.get("actions")) {
                            String executedName = executeSafeAiAction(act);
                            if (executedName != null) {
                                executed.add(executedName);
                            }
                        }
                        String matched = executed.isEmpty() ? "ELAY Agent" : String.join(",", executed);
                        sendResult(responder, 2, startNs, "ok", matched, reply.isEmpty() ? "Выполнено" : reply, tClient);
                        return;
                    }
                } catch (Exception ignored) {
                    // Not a JSON action plan; proceed with plain-text agent report
                }
            }

            // Primary scenario: autonomous ELAY Agent executed the task directly and returned a short text report
            sendResult(responder, 2, startNs, "ok", "ELAY Agent", content, tClient);
        } catch (Exception e) {
            sendResult(responder, 2, startNs, "error", "none",
                "Ошибка Tier 2 AI: " + e.getMessage(), tClient);
        }
    }

    private String executeSafeAiAction(JsonNode act) {
        if (act == null || !act.isObject()) return null;
        String action = act.path("action").asText("").trim().toLowerCase(Locale.ROOT);
        switch (action) {
            case "set_volume" -> {
                int vol = Math.max(0, Math.min(100, act.path("vol").asInt(50)));
                sendWorkerJson("set_volume", "vol", vol);
                return "set_volume:" + vol;
            }
            case "set_app_volume", "set_mixer", "set_mixer_volume" -> {
                String appRaw = act.path("app").asText(act.path("name").asText("")).trim();
                int vol = Math.max(0, Math.min(100, act.path("vol").asInt(act.path("val").asInt(50))));
                if (!appRaw.isEmpty()) {
                    String resolvedProc = resolveProcessForAiApp(appRaw);
                    sendAppVolumeToWorker(resolvedProc, vol);
                    return "set_app_volume:" + resolvedProc + ":" + vol;
                }
                return null;
            }
            case "mute_mic" -> {
                int muteVal = act.path("mute").isBoolean()
                    ? (act.path("mute").asBoolean() ? 1 : 0)
                    : (act.path("mute").asInt(1) != 0 ? 1 : 0);
                sendWorkerJson("mute_mic", "mute", muteVal);
                return "mute_mic:" + muteVal;
            }
            case "media" -> {
                String mc = act.path("cmd").asText("").toLowerCase(Locale.ROOT);
                switch (mc) {
                    case "play_pause" -> input.pressKeys(List.of("media_play_pause"));
                    case "next" -> input.pressKeys(List.of("media_next"));
                    case "prev" -> input.pressKeys(List.of("media_prev"));
                    case "stop" -> input.pressKeys(List.of("media_stop"));
                    default -> { return null; }
                }
                return "media:" + mc;
            }
            case "key_press" -> {
                JsonNode keysNode = act.path("keys");
                if (keysNode.isArray()) {
                    List<String> keys = new ArrayList<>();
                    keysNode.forEach(k -> keys.add(k.asText()));
                    if (!keys.isEmpty()) {
                        input.pressKeys(keys);
                        return "key_press:" + String.join("+", keys);
                    }
                }
                return null;
            }
            case "text_input" -> {
                String txt = act.path("text").asText("");
                if (!txt.isEmpty()) {
                    input.textInput(txt);
                    return "text_input";
                }
                return null;
            }
            case "run" -> {
                String path = act.path("path").asText("").trim();
                if (!path.isEmpty()) {
                    ObjectNode cmd = mapper.createObjectNode();
                    cmd.put("action", "run");
                    cmd.put("path", path);
                    worker.sendCommand(cmd.toString());
                    return "run:" + path;
                }
                return null;
            }
            case "mouse_click" -> {
                String btn = act.path("button").asText("left");
                boolean dbl = act.path("double").asBoolean(false);
                input.mouseClick(btn, dbl);
                return "mouse_click:" + btn;
            }
            case "mouse_scroll" -> {
                int dx = act.path("dx").asInt(0);
                int dy = act.path("dy").asInt(0);
                if (dx != 0 || dy != 0) {
                    input.mouseScroll(dx, dy);
                    return "mouse_scroll:" + dx + "," + dy;
                }
                return null;
            }
            case "power" -> {
                String pCmd = act.path("cmd").asText(act.path("mode").asText("")).trim().toLowerCase(Locale.ROOT);
                switch (pCmd) {
                    case "sleep", "restart", "shutdown" -> {
                        ObjectNode cmd = mapper.createObjectNode();
                        cmd.put("action", pCmd);
                        worker.sendCommand(cmd.toString());
                        return "power:" + pCmd;
                    }
                    case "lock" -> {
                        input.pressKeys(List.of("win", "l"));
                        return "power:lock";
                    }
                    default -> { return null; }
                }
            }
            case "screenshot" -> {
                input.pressKeys(List.of("win", "printscreen"));
                return "screenshot";
            }
            case "minimize_app" -> {
                ObjectNode cmd = mapper.createObjectNode();
                cmd.put("action", "minimize_app");
                worker.sendCommand(cmd.toString());
                return "minimize_app";
            }
            case "close_app" -> {
                String name = act.path("name").asText(act.path("app").asText("")).trim();
                if (!name.isEmpty()) {
                    ObjectNode cmd = mapper.createObjectNode();
                    cmd.put("action", "close_app");
                    cmd.put("name", name.endsWith(".exe") ? name : (name + ".exe"));
                    worker.sendCommand(cmd.toString());
                    return "close_app:" + name;
                } else {
                    input.pressKeys(List.of("alt", "f4"));
                    return "close_app:active";
                }
            }
            default -> {
                return null;
            }
        }
    }

    private String stripCodeFences(String text) {
        String s = text.trim();
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            if (firstNewline > 0) {
                s = s.substring(firstNewline + 1);
            }
            if (s.endsWith("```")) {
                s = s.substring(0, s.length() - 3);
            }
        }
        return s.trim();
    }

    private String extractJsonObject(String text) {
        String s = text.trim();
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return s.substring(start, end + 1);
        }
        return s;
    }

    private void sendWorkerJson(String action, String key, int value) {
        ObjectNode node = mapper.createObjectNode();
        node.put("action", action);
        node.put(key, value);
        worker.sendCommand(node.toString());
    }

    private void sendAppVolumeToWorker(String processName, int vol) {
        ObjectNode node = mapper.createObjectNode();
        node.put("action", "set_mixer");
        node.put("app", processName.toLowerCase(Locale.ROOT));
        node.put("vol", Math.max(0, Math.min(100, vol)));
        worker.sendCommand(node.toString());
    }

    private void sendResult(Consumer<String> responder, int tier, long startNs,
                            String status, String matchedAction, String reply, long tClient) {
        long latencyMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        ObjectNode res = mapper.createObjectNode();
        res.put("type", "voice_result");
        res.put("tier", tier);
        res.put("latency_ms", latencyMs);
        res.put("status", status);
        res.put("matched_action", matchedAction);
        res.put("reply", reply);
        res.put("t_client", tClient);
        try {
            responder.accept(res.toString());
        } catch (Exception ignored) {}
    }

    private static class Tier1Match {
        final String action;
        final String reply;

        Tier1Match(String action, String reply) {
            this.action = action;
            this.reply = reply;
        }
    }

    private static class MatchedAudioApp {
        final String processName;
        final String displayName;
        final int currentVol;

        MatchedAudioApp(String processName, String displayName, int currentVol) {
            this.processName = processName;
            this.displayName = displayName;
            this.currentVol = currentVol;
        }
    }
}
