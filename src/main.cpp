#include <Arduino.h>
#include <atomic>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <LittleFS.h>
#include <driver/gpio.h>
#include <driver/i2s_std.h>
#include <driver/rtc_io.h>
#include <esp_sleep.h>
#include <esp_timer.h>
#include <soc/gpio_reg.h>
#include <soc/rtc_cntl_reg.h>
// NimBLE API for direct notification calls with congestion retry. The Arduino
// BLE wrapper calls ble_gatts_notify_custom but silently aborts on non-zero
// return (e.g. BLE_HS_ENOMEM when the mbuf pool is exhausted). We call it
// ourselves so we can retry instead of losing data.
#include <host/ble_gatt.h>
#include <host/ble_hs_mbuf.h>
#include <nvs.h>
#include <nvs_flash.h>

#ifndef DEBUG
#define DEBUG 0
#endif

#if DEBUG
  #define DBG(...) Serial.printf(__VA_ARGS__)
#else
  #define DBG(...)
#endif

static const int pin_button = 2;
static const int pin_battery = 3;
static const int pin_mic_power = 9;

// INMP441 I2S pin assignments.
static const int pin_i2s_sck = 6;
static const int pin_i2s_ws = 5;
static const int pin_i2s_sd = 7;

static const int sample_rate = 16000;
static const unsigned long minimum_recording_milliseconds = 1000;

// Samples to discard after I2S init to skip the INMP441's internal startup
// transient (~100ms at 16 kHz).
static const size_t i2s_startup_discard_samples = 1600;

// IMA ADPCM step size table — indexed by step_index (0..88).
static const int16_t adpcm_step_table[89] = {
    7,     8,     9,     10,    11,    12,    13,    14,    16,    17,
    19,    21,    23,    25,    28,    31,    34,    37,    41,    45,
    50,    55,    60,    66,    73,    80,    88,    97,    107,   118,
    130,   143,   157,   173,   190,   209,   230,   253,   279,   307,
    337,   371,   408,   449,   494,   544,   598,   658,   724,   796,
    876,   963,   1060,  1166,  1282,  1411,  1552,  1707,  1878,  2066,
    2272,  2499,  2749,  3024,  3327,  3660,  4026,  4428,  4871,  5358,
    5894,  6484,  7132,  7845,  8630,  9493,  10442, 11487, 12635, 13899,
    15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767};

// Maps each encoded nibble to a step_index adjustment.
static const int8_t adpcm_index_table[16] = {-1, -1, -1, -1, 2, 4, 6, 8,
                                              -1, -1, -1, -1, 2, 4, 6, 8};

struct adpcm_state {
  int16_t predicted_sample;
  uint8_t step_index;
};

// Encode one 16-bit signed PCM sample into a 4-bit IMA ADPCM nibble.
static uint8_t adpcm_encode_sample(int16_t sample, adpcm_state &state) {
  int32_t difference = sample - state.predicted_sample;
  uint8_t nibble = 0;
  if (difference < 0) {
    nibble = 8;
    difference = -difference;
  }

  int16_t step = adpcm_step_table[state.step_index];
  // Quantize the difference against the current step size. Each bit in the
  // nibble represents whether the difference exceeds successively halved
  // fractions of the step.
  int32_t delta = step >> 3;
  if (difference >= step) {
    nibble |= 4;
    difference -= step;
    delta += step;
  }
  step >>= 1;
  if (difference >= step) {
    nibble |= 2;
    difference -= step;
    delta += step;
  }
  step >>= 1;
  if (difference >= step) {
    nibble |= 1;
    delta += step;
  }

  // Apply the reconstructed delta so the decoder stays in sync with us.
  if (nibble & 8) {
    state.predicted_sample -= delta;
  } else {
    state.predicted_sample += delta;
  }
  if (state.predicted_sample > 32767) {
    state.predicted_sample = 32767;
  } else if (state.predicted_sample < -32768) {
    state.predicted_sample = -32768;
  }

  int new_index = state.step_index + adpcm_index_table[nibble];
  if (new_index < 0) {
    new_index = 0;
  } else if (new_index > 88) {
    new_index = 88;
  }
  state.step_index = (uint8_t)new_index;

  return nibble;
}

// Lock-free single-producer single-consumer ring buffer for draining ADPCM
// output to LittleFS. The sampling loop (producer) and a separate flash-
// writer FreeRTOS task (consumer) run on different cores so flash page-erase
// stalls never block sample capture. At 16 kHz ADPCM (8 KB/s), 32 KB gives
// ~4 seconds of headroom to absorb worst-case LittleFS page-erase stalls.
static const size_t ring_buffer_capacity = 32768;
static uint8_t ring_buffer[ring_buffer_capacity];
static volatile size_t ring_buffer_head = 0; // read index (consumer)
static volatile size_t ring_buffer_tail = 0; // write index (producer)

static void ring_buffer_reset() {
  ring_buffer_head = 0;
  ring_buffer_tail = 0;
}

static void ring_buffer_push(uint8_t byte) {
  size_t next_tail = (ring_buffer_tail + 1) % ring_buffer_capacity;
  if (next_tail == ring_buffer_head) {
    // Buffer full — sample lost. Shouldn't happen with the writer task
    // draining continuously, but prevents corruption if it does.
    return;
  }
  ring_buffer[ring_buffer_tail] = byte;
  ring_buffer_tail = next_tail;
}

// Writer task state — offloads flash writes to core 0 so the sampling
// loop on core 1 never stalls on LittleFS page erases.
static volatile bool writer_active = false;
static volatile bool writer_error = false;
static volatile bool writer_done = false;

static void flash_writer_task(void *param) {
  File *file = (File *)param;
  while (writer_active || ring_buffer_head != ring_buffer_tail) {
    size_t h = ring_buffer_head;
    size_t t = ring_buffer_tail;
    if (h == t) {
      vTaskDelay(1);
      continue;
    }
    // Write the largest contiguous chunk available.
    size_t contiguous = (t > h) ? (t - h) : (ring_buffer_capacity - h);
    size_t written = file->write(&ring_buffer[h], contiguous);
    if (written != contiguous) {
      writer_error = true;
      break;
    }
    ring_buffer_head = (h + written) % ring_buffer_capacity;
  }
  writer_done = true;
  vTaskDelete(nullptr);
}

static const char *service_uuid = "19b10000-e8f2-537e-4f6c-d104768a1214";
static const char *characteristic_file_count_uuid =
    "19b10001-e8f2-537e-4f6c-d104768a1214";
static const char *characteristic_file_info_uuid =
    "19b10002-e8f2-537e-4f6c-d104768a1214";
static const char *characteristic_audio_data_uuid =
    "19b10003-e8f2-537e-4f6c-d104768a1214";
static const char *characteristic_command_uuid =
    "19b10004-e8f2-537e-4f6c-d104768a1214";
static const char *characteristic_voltage_uuid =
    "19b10005-e8f2-537e-4f6c-d104768a1214";
static const char *characteristic_pairing_uuid =
    "19b10006-e8f2-537e-4f6c-d104768a1214";
static const char *characteristic_click_count_uuid =
    "19b10007-e8f2-537e-4f6c-d104768a1214";

static const uint8_t command_request_next = 0x01;
static const uint8_t command_ack_received = 0x02;
static const uint8_t command_sync_done = 0x03;
static const uint8_t command_start_stream = 0x04;
static const uint8_t command_enter_bootloader = 0x05;
static const uint8_t command_erase_pair_token = 0x06;

static const unsigned long ble_keepalive_milliseconds = 10000;

static BLEServer *ble_server = nullptr;
static BLECharacteristic *file_count_characteristic = nullptr;
static BLECharacteristic *file_info_characteristic = nullptr;
static BLECharacteristic *audio_data_characteristic = nullptr;
static BLECharacteristic *voltage_characteristic = nullptr;
static BLECharacteristic *pairing_characteristic = nullptr;
static BLECharacteristic *click_count_characteristic = nullptr;
static BLEAdvertising *ble_advertising = nullptr;

// Lock-free single-producer (BLE callback) single-consumer (loop()) command
// queue. Replaces the old single-byte pending_command which silently dropped
// commands when a new one arrived before the previous was processed.
static const size_t command_queue_capacity = 8;
static volatile uint8_t command_queue[command_queue_capacity];
static volatile size_t command_queue_head = 0;
static volatile size_t command_queue_tail = 0;

static void command_queue_push(uint8_t command) {
  size_t next_tail = (command_queue_tail + 1) % command_queue_capacity;
  if (next_tail == command_queue_head) {
    return;
  }
  command_queue[command_queue_tail] = command;
  command_queue_tail = next_tail;
}

// Returns the next command, or 0 if the queue is empty.
static uint8_t command_queue_pop() {
  if (command_queue_head == command_queue_tail) {
    return 0;
  }
  uint8_t command = command_queue[command_queue_head];
  command_queue_head = (command_queue_head + 1) % command_queue_capacity;
  return command;
}

static void command_queue_clear() {
  command_queue_head = 0;
  command_queue_tail = 0;
}
static volatile bool client_connected = false;
static volatile bool connection_authenticated = false;
// Handle of the one client that owns the session. A second connection is
// refused in onConnect(), and only this handle may clear the session state in
// onDisconnect(). 0xFFFF is BLE_HS_CONN_HANDLE_NONE.
static volatile uint16_t owning_connection_id = 0xFFFF;
static volatile uint16_t pending_recording_count = 0;
// Clicks of the last completed gesture, waiting for an authenticated read.
// Kept in RAM only: a click acts on the phone when it arrives, so one that
// cannot be delivered before the pendant sleeps is dropped rather than
// replayed later, when it would fire the gesture at the wrong moment. The
// exchange in the read callback makes the read-and-clear atomic.
static std::atomic<uint8_t> pending_click_count{0};
static volatile bool sleep_requested = false;
// Set on the Arduino task before a loop() recording stops advertising or
// disconnects a client, read on the NimBLE host task in onDisconnect(). It
// stays set until that recording's start_ble_if_needed() has run, so the
// disconnect callback neither resumes advertising while the microphone is
// capturing nor requests a sleep the recording path then has to undo. A
// recording must never overlap a connection: loop() cannot refresh File Info
// while it records, so the phone would read a stale value and could ACK (and
// the pendant delete) a file it never streamed.
static volatile bool recording_in_progress = false;
static bool littlefs_ready = false;
static bool littlefs_mount_attempted = false;
static String current_stream_path = "";
static File pending_stream_file;
static unsigned long ble_active_until_milliseconds = 0;
static unsigned long hard_sleep_deadline_milliseconds = 0;

static String normalize_path(const char *name) {
  if (name == nullptr) {
    return "";
  }
  String path = String(name);
  if (path.startsWith("/")) {
    return path;
  }
  return String("/") + path;
}

static void set_status_led_off() {
#if defined(RGB_BUILTIN)
  rgbLedWrite(RGB_BUILTIN, 0, 0, 0);
#endif

#if defined(PIN_NEOPIXEL)
  pinMode(PIN_NEOPIXEL, OUTPUT);
  digitalWrite(PIN_NEOPIXEL, LOW);
#endif
}

static bool ble_window_active() {
  return (long)(ble_active_until_milliseconds - millis()) > 0;
}

static void start_ble_advertising() {
  if (ble_advertising == nullptr) {
    return;
  }
  // A live client already owns the session. Advertising now would let a second
  // phone connect, and connection_authenticated is global, so that second link
  // would inherit the first one's authentication. The timers are still set so
  // that, once a disconnecting client is gone, ensure_advertising() finds the
  // window open and advertises the new recording or click.
  ble_active_until_milliseconds = millis() + ble_keepalive_milliseconds;
  hard_sleep_deadline_milliseconds = millis() + 30000;
  if (client_connected) {
    return;
  }
  DBG("[ble] advertising start cli=%d t=%lu\r\n", client_connected, millis());
  if (!ble_advertising->start()) {
    DBG("[ble] advertising start failed\r\n");
  }
}

// Level-triggered check of advertising, run on every loop() pass. A connection
// or a recording can stop advertising after the event that would have
// restarted it, so an edge-triggered restart always has a window to lose. This
// check deliberately leaves both sleep timers alone, so an unauthenticated
// connect and disconnect cycle cannot keep the pendant awake.
//
// The same check stops advertising while a client is connected, because "no
// client and not advertising" does not mean "no link". The NimBLE build in
// this Arduino core has CONFIG_BT_NIMBLE_ENABLE_CONN_REATTEMPT: at connection
// complete it clears its advertising state at once, but calls onConnect() only
// after the version and feature exchange with the peer, about 50 ms later. In
// that gap the restart below fires on a link that is already up. Advertising
// on a live link let the phone start a new session on it about once a second,
// each session pushed the hard deadline out, and Android never dropped the
// link, so the pendant stayed awake until the battery was empty. Asking the
// stack whether a link exists would close the gap itself, but that state is
// private to NimBLE; stopping here costs some tens of milliseconds of extra
// advertising, and a second client that connects in that time is refused in
// onConnect().
static void ensure_advertising() {
  if (ble_advertising == nullptr) {
    return;
  }
  if (client_connected) {
    if (ble_advertising->isAdvertising()) {
      DBG("[ble] advertising stop, client connected t=%lu\r\n", millis());
      if (!ble_advertising->stop()) {
        DBG("[ble] advertising stop failed\r\n");
      }
    }
    return;
  }
  bool something_pending =
      pending_recording_count > 0 || pending_click_count > 0;
  if (recording_in_progress || !something_pending || !ble_window_active() ||
      ble_advertising->isAdvertising()) {
    return;
  }
  DBG("[ble] advertising restart cli=%d t=%lu\r\n", client_connected,
      millis());
  if (!ble_advertising->start()) {
    DBG("[ble] advertising restart failed\r\n");
  }
}

static void configure_button_wakeup() {
  esp_sleep_enable_ext0_wakeup((gpio_num_t)pin_button, 0);
  rtc_gpio_pullup_en((gpio_num_t)pin_button);
  rtc_gpio_pulldown_dis((gpio_num_t)pin_button);
}

// `reason` only names the caller for the debug log; each caller has a distinct
// sleep path and the log alone cannot tell which one fired.
static void enter_deep_sleep(const char *reason) {
  DBG("[sleep] deep sleep: %s\r\n", reason);
  set_status_led_off();
  if (ble_advertising != nullptr) {
    ble_advertising->stop();
  }
  delay(20);
  // Hold the mic power pin LOW during deep sleep so the INMP441's internal
  // pull-up cannot draw current while the chip is sleeping. Without this hold,
  // the pin floats and the pull-up draws ~1.4 mA continuously.
  gpio_hold_en((gpio_num_t)pin_mic_power);
  gpio_deep_sleep_hold_en();
#if DEBUG
  // The UART has no chance to drain once the chip is asleep, so the last lines
  // (including this one) would otherwise be lost.
  Serial.flush();
#endif
  esp_deep_sleep_start();
}

static bool ensure_littlefs_ready() {
  if (littlefs_ready) {
    return true;
  }
  if (littlefs_mount_attempted) {
    return false;
  }

  littlefs_mount_attempted = true;
  littlefs_ready = LittleFS.begin(false);
  if (!littlefs_ready) {
    littlefs_ready = LittleFS.begin(true);
  }
  return littlefs_ready;
}

// Extracts the numeric ID from a recording filename like "rec_000012.ima".
// Returns -1 if the name doesn't match the expected pattern.
static long parse_recording_id(const String &name) {
  String stripped = name;
  if (stripped.startsWith("/")) {
    stripped = stripped.substring(1);
  }
  if (!stripped.startsWith("rec_")) {
    return -1;
  }
  int dot = stripped.indexOf('.');
  if (dot < 0) {
    return -1;
  }
  String suffix = stripped.substring(dot);
  if (suffix != ".ima" && suffix != ".raw") {
    return -1;
  }
  String id_str = stripped.substring(4, dot);
  if (id_str.length() == 0) {
    return -1;
  }
  return id_str.toInt();
}

// Returns the next available recording ID by scanning existing filenames.
static long next_recording_id() {
  if (!ensure_littlefs_ready()) {
    return 1;
  }

  long max_id = 0;
  File root = LittleFS.open("/");
  File entry = root.openNextFile();
  while (entry) {
    long id = parse_recording_id(String(entry.name()));
    if (id > max_id) {
      max_id = id;
    }
    entry = root.openNextFile();
  }
  return max_id + 1;
}

// Remove any 0-byte recording files left behind by failed writes or
// filesystem corruption. These zombie files can't be streamed or deleted
// during normal sync, so they cause the transfer loop to repeat forever.
static void remove_empty_recordings() {
  if (!ensure_littlefs_ready()) {
    return;
  }

  File root = LittleFS.open("/");
  File entry = root.openNextFile();
  // Collect paths first — modifying the filesystem while iterating is unsafe.
  String to_remove[32];
  int remove_count = 0;
  while (entry && remove_count < 32) {
    String name = String(entry.name());
    if (parse_recording_id(name) >= 0 && entry.size() == 0) {
      to_remove[remove_count++] = normalize_path(entry.name());
    }
    entry = root.openNextFile();
  }

  for (int i = 0; i < remove_count; i++) {
    LittleFS.remove(to_remove[i]);
  }
}

static int count_recordings() {
  if (!ensure_littlefs_ready()) {
    return 0;
  }

  int count = 0;
  File root = LittleFS.open("/");
  File entry = root.openNextFile();
  while (entry) {
    if (parse_recording_id(String(entry.name())) >= 0) {
      count++;
    }
    entry = root.openNextFile();
  }
  return count;
}

// Returns the path of the oldest recording (lowest numeric ID).
static String next_recording_path() {
  if (!ensure_littlefs_ready()) {
    return "";
  }

  long lowest_id = -1;
  String lowest_path = "";

  File root = LittleFS.open("/");
  File entry = root.openNextFile();
  while (entry) {
    String name = String(entry.name());
    long id = parse_recording_id(name);
    if (id >= 0 && (lowest_id < 0 || id < lowest_id)) {
      lowest_id = id;
      lowest_path = normalize_path(entry.name());
    }
    entry = root.openNextFile();
  }
  return lowest_path;
}

static void update_file_count() {
  uint16_t file_count = (uint16_t)count_recordings();
  pending_recording_count = file_count;
  if (file_count_characteristic != nullptr) {
    file_count_characteristic->setValue(file_count);
  }
}

// Buffer size for each i2s_channel_read() call. In stereo mode each frame
// contains a left and a right 32-bit sample, so 512 frames = 1024 int32_t
// values and yields 256 usable mono samples (~16ms at 16 kHz).
static const size_t i2s_read_frames = 512;

static i2s_chan_handle_t i2s_rx_channel = nullptr;

static bool i2s_init() {
  i2s_chan_config_t channel_config = I2S_CHANNEL_DEFAULT_CONFIG(
      I2S_NUM_AUTO, I2S_ROLE_MASTER);
  if (i2s_new_channel(&channel_config, nullptr, &i2s_rx_channel) != ESP_OK) {
    DBG("[rec] i2s_new_channel failed\r\n");
    return false;
  }

  i2s_std_config_t std_config = {
      .clk_cfg = I2S_STD_CLK_DEFAULT_CONFIG(sample_rate),
      .slot_cfg = I2S_STD_PHILIPS_SLOT_DEFAULT_CONFIG(I2S_DATA_BIT_WIDTH_32BIT,
                                                       I2S_SLOT_MODE_STEREO),
      .gpio_cfg = {
          .mclk = I2S_GPIO_UNUSED,
          .bclk = (gpio_num_t)pin_i2s_sck,
          .ws   = (gpio_num_t)pin_i2s_ws,
          .dout = I2S_GPIO_UNUSED,
          .din  = (gpio_num_t)pin_i2s_sd,
          .invert_flags = {
              .mclk_inv = false,
              .bclk_inv = false,
              .ws_inv   = false,
          },
      },
  };

  if (i2s_channel_init_std_mode(i2s_rx_channel, &std_config) != ESP_OK) {
    DBG("[rec] i2s_channel_init_std_mode failed\r\n");
    i2s_del_channel(i2s_rx_channel);
    i2s_rx_channel = nullptr;
    return false;
  }

  if (i2s_channel_enable(i2s_rx_channel) != ESP_OK) {
    DBG("[rec] i2s_channel_enable failed\r\n");
    i2s_del_channel(i2s_rx_channel);
    i2s_rx_channel = nullptr;
    return false;
  }

  return true;
}

static void i2s_deinit() {
  if (i2s_rx_channel != nullptr) {
    i2s_channel_disable(i2s_rx_channel);
    i2s_del_channel(i2s_rx_channel);
    i2s_rx_channel = nullptr;
  }
}

// Raw I2S statistics, debug builds only. They separate a dead microphone (all
// zeros, or one slot stuck) from a quiet room, which the PCM8 output alone
// cannot distinguish. Everything here is compiled out of normal builds so the
// capture path keeps exactly the same instructions per sample.
#if DEBUG
struct i2s_slot_stats {
  uint32_t words;
  uint32_t nonzero;
  int32_t minimum;
  int32_t maximum;
};

struct i2s_stats {
  i2s_slot_stats left;
  i2s_slot_stats right;
};

static void i2s_stats_reset(i2s_stats &stats) {
  stats.left = {0, 0, INT32_MAX, INT32_MIN};
  stats.right = {0, 0, INT32_MAX, INT32_MIN};
}

static void i2s_stats_add(i2s_slot_stats &stats, int32_t value) {
  stats.words++;
  if (value != 0) {
    stats.nonzero++;
  }
  if (value < stats.minimum) {
    stats.minimum = value;
  }
  if (value > stats.maximum) {
    stats.maximum = value;
  }
}

// Adds every int32 word of one i2s_channel_read() result. In stereo mode the
// even indices are the left slot (INMP441 data) and the odd the right one.
static void i2s_stats_add_words(i2s_stats &stats, const int32_t *words,
                                size_t word_count) {
  for (size_t i = 0; i + 1 < word_count; i += 2) {
    i2s_stats_add(stats.left, words[i]);
    i2s_stats_add(stats.right, words[i + 1]);
  }
}

static void i2s_stats_log(const char *stage, const i2s_stats &stats) {
  DBG("[rec] %s left n=%lu nz=%lu min=%ld max=%ld right n=%lu nz=%lu "
      "min=%ld max=%ld\r\n",
      stage, (unsigned long)stats.left.words, (unsigned long)stats.left.nonzero,
      (long)stats.left.minimum, (long)stats.left.maximum,
      (unsigned long)stats.right.words, (unsigned long)stats.right.nonzero,
      (long)stats.right.minimum, (long)stats.right.maximum);
}
#endif

static bool record_and_save() {
  bool recording_saved = false;

  digitalWrite(pin_mic_power, HIGH);
  // The mic is powered from a GPIO, so prove the pin is actually driven: a
  // floating supply would explain digital zeros that the wiring does not.
  DBG("[rec] mic power pin=%d\r\n", digitalRead(pin_mic_power));

  if (!i2s_init()) {
    digitalWrite(pin_mic_power, LOW);
    return false;
  }

  do {
    if (!ensure_littlefs_ready()) {
      break;
    }

    char filename[40];
    snprintf(filename, sizeof(filename), "/rec_%06ld.ima", next_recording_id());

    File file = LittleFS.open(filename, FILE_WRITE);
    if (!file) {
      DBG("[rec] start %s: open failed\r\n", filename);
      break;
    }
    DBG("[rec] start %s\r\n", filename);

    // Reserve space for the sample count header — we'll fill it in after
    // recording finishes, once we know the actual count.
    uint32_t placeholder = 0;
    file.write((uint8_t *)&placeholder, sizeof(placeholder));

    ring_buffer_reset();
    adpcm_state encoder_state = {0, 0};

    // Start the flash writer on core 0 so page-erase stalls never block
    // the sampling loop running here on core 1.
    writer_active = true;
    writer_error = false;
    writer_done = false;
    TaskHandle_t writer_handle = nullptr;
    if (xTaskCreatePinnedToCore(flash_writer_task, "flash_wr", 4096, &file,
                                1, &writer_handle, 0) != pdPASS) {
      file.close();
      LittleFS.remove(filename);
      break;
    }

    // In stereo mode each frame has two 32-bit slots (left + right).
    // The INMP441 outputs 24-bit audio left-justified in the left slot;
    // >> 16 yields a signed 16-bit sample.
    static int32_t i2s_buf[i2s_read_frames * 2];
    size_t bytes_read = 0;

    // Discard the first ~100ms of samples to skip the INMP441 startup
    // transient. In stereo mode each frame is two int32_t values (L+R),
    // so divide by 2 to count mono samples.
    size_t discarded = 0;
#if DEBUG
    i2s_stats discard_stats;
    i2s_stats_reset(discard_stats);
#endif
    while (discarded < i2s_startup_discard_samples) {
      esp_err_t err = i2s_channel_read(i2s_rx_channel, i2s_buf, sizeof(i2s_buf),
                                       &bytes_read, portMAX_DELAY);
      if (err != ESP_OK) {
        DBG("[rec] i2s_channel_read error %d in discard loop\r\n", err);
        break;
      }
      discarded += bytes_read / sizeof(int32_t) / 2;
#if DEBUG
      i2s_stats_add_words(discard_stats, i2s_buf,
                          bytes_read / sizeof(int32_t));
#endif
    }
#if DEBUG
    // Shows whether the microphone comes alive during the ~100ms it takes to
    // discard the startup transient.
    i2s_stats_log("discard", discard_stats);
#endif

    unsigned long record_start_milliseconds = millis();
    uint32_t sample_count = 0;
    // Tracks whether we're holding an incomplete byte (the low nibble has
    // been written but the high nibble hasn't arrived yet).
    bool nibble_pending = false;
    uint8_t packed_byte = 0;
#if DEBUG
    i2s_stats capture_stats;
    i2s_stats_reset(capture_stats);
#endif

    while (digitalRead(pin_button) == LOW && !writer_error) {
      esp_err_t err = i2s_channel_read(i2s_rx_channel, i2s_buf,
                                       sizeof(i2s_buf), &bytes_read,
                                       portMAX_DELAY);
      if (err != ESP_OK) {
        DBG("[rec] i2s_channel_read error %d\r\n", err);
        break;
      }

      size_t total_samples = bytes_read / sizeof(int32_t);
      for (size_t i = 0; i < total_samples; i += 2) {
#if DEBUG
        i2s_stats_add(capture_stats.left, i2s_buf[i]);
        i2s_stats_add(capture_stats.right, i2s_buf[i + 1]);
#endif
        // Stereo interleave: even indices are left channel (INMP441 data).
        int16_t sample_16 = (int16_t)(i2s_buf[i] >> 16);
        uint8_t nibble = adpcm_encode_sample(sample_16, encoder_state);
        sample_count++;

        // Pack two nibbles per byte, low nibble first.
        if (!nibble_pending) {
          packed_byte = nibble & 0x0F;
          nibble_pending = true;
        } else {
          packed_byte |= (nibble << 4);
          ring_buffer_push(packed_byte);
          nibble_pending = false;
        }
      }
    }

    // Flush the trailing nibble if the sample count was odd.
    if (nibble_pending) {
      ring_buffer_push(packed_byte);
    }

#if DEBUG
    i2s_stats_log("capture", capture_stats);
#endif

    // Signal the writer task to drain remaining data and wait for it.
    writer_active = false;
    while (!writer_done) {
      delay(1);
    }

    unsigned long duration_milliseconds = millis() - record_start_milliseconds;
    DBG("[rec] captured %lu ms, %u samples, writer_error=%d\r\n",
        duration_milliseconds, sample_count, (int)writer_error);
    if (duration_milliseconds < minimum_recording_milliseconds) {
      DBG("[rec] too short (%lu ms), removed %s\r\n", duration_milliseconds,
          filename);
      file.close();
      LittleFS.remove(filename);
      break;
    }

    // If the flash writer hit an error (e.g. storage full), some samples
    // encoded into the ring buffer never made it to flash. Recompute the
    // sample count from the actual file size so the header stays consistent.
    if (writer_error) {
      size_t data_bytes = file.size() - sizeof(uint32_t);
      sample_count = data_bytes * 2;
    }

    // Seek back and write the actual sample count into the header.
    file.seek(0);
    file.write((uint8_t *)&sample_count, sizeof(sample_count));
#if DEBUG
    uint32_t saved_file_size = file.size();
#endif
    file.close();

    recording_saved = true;
    DBG("[rec] saved %s (%u bytes)\r\n", filename, saved_file_size);
    update_file_count();
  } while (false);

  i2s_deinit();
  digitalWrite(pin_mic_power, LOW);

  // Wait for the button to be released before returning. When storage is
  // full the recording loop exits while the button is still held — without
  // this wait the device would deep-sleep and immediately re-wake (the
  // button LOW triggers EXT0), burning battery in a tight reboot loop.
  DBG("[rec] wait for button release, button=%d\r\n", digitalRead(pin_button));
  while (digitalRead(pin_button) == LOW) {
    delay(20);
  }
  DBG("[rec] button released\r\n");

  return recording_saved;
}

// Send a BLE notification via NimBLE's ble_gatts_notify_custom(), retrying
// when the call fails due to mbuf pool exhaustion (BLE_HS_ENOMEM) or other
// transient congestion. The Arduino BLE wrapper also calls this function
// internally, but on any non-zero return it aborts the entire transfer —
// which caused ~70% of file data to be silently lost during streaming.
static bool send_notification(uint16_t connection_id, uint16_t attribute_handle,
                              uint8_t *data, int length) {
  for (int attempt = 0; attempt < 200; attempt++) {
    // ble_gatts_notify_custom consumes the mbuf regardless of success or
    // failure, so we must allocate a fresh one on every attempt.
    struct os_mbuf *om = ble_hs_mbuf_from_flat(data, length);
    if (om == nullptr) {
      delay(5);
      continue;
    }

    int rc = ble_gatts_notify_custom(connection_id, attribute_handle, om);
    if (rc == 0) {
      return true;
    }
    // Non-zero means congestion (BLE_HS_ENOMEM = 6, BLE_HS_EBUSY = 15, etc).
    // Wait briefly for the BLE stack to drain and retry.
    delay(5);
  }
  return false;
}

// Opens the next recording file and sets file_info_characteristic so the
// client can read the file size before streaming begins. The file handle is
// kept open in pending_stream_file for stream_prepared_file() to consume.
static void prepare_current_file() {
  if (!client_connected || ble_server == nullptr) {
    return;
  }

  current_stream_path = next_recording_path();
  if (current_stream_path.length() == 0) {
    DBG("[ble] prepare: no file\r\n");
    uint32_t empty = 0;
    file_info_characteristic->setValue(empty);
    return;
  }

  pending_stream_file = LittleFS.open(current_stream_path, FILE_READ);
  if (!pending_stream_file) {
    DBG("[ble] prepare %s: open failed\r\n", current_stream_path.c_str());
    current_stream_path = "";
    uint32_t empty = 0;
    file_info_characteristic->setValue(empty);
    return;
  }

  uint32_t file_size = pending_stream_file.size();
  DBG("[ble] prepare %s (%u bytes)\r\n", current_stream_path.c_str(),
      file_size);
  file_info_characteristic->setValue(file_size);
}

// Streams the file prepared by prepare_current_file() via BLE notifications,
// then closes the file handle. No-op if no file was prepared.
//
// Returns true when the button was pressed mid-stream: the caller records at
// once, and drops the connection itself (see record_from_button()) so every
// recording follows the same path. The file was never ACKed, so it stays on
// flash and syncs again in the next session.
static bool stream_prepared_file() {
  if (!pending_stream_file) {
    DBG("[ble] stream_prepared_file called with no prepared file\r\n");
    return false;
  }

  // The byte counters and the end reason exist only for the debug log; keeping
  // them out of the normal build avoids per-chunk work on the stream path.
#if DEBUG
  uint32_t file_size = pending_stream_file.size();
  uint32_t bytes_sent = 0;
  const char *end_reason = "complete";
#endif

  if (!client_connected || ble_server == nullptr) {
    pending_stream_file.close();
#if DEBUG
    DBG("[ble] stream end: disconnected before start, 0/%u bytes\r\n",
        file_size);
#endif
    return false;
  }

  uint16_t connection_id = owning_connection_id;
  uint16_t attribute_handle = audio_data_characteristic->getHandle();

  // BLE notification payload is MTU minus 3 bytes of ATT header. Fall back to
  // 20 if the server reports an unexpectedly low value.
  uint16_t mtu = ble_server->getPeerMTU(connection_id);
  int chunk_size = (mtu > 3) ? (mtu - 3) : 20;
  uint8_t chunk[512];
  if (chunk_size > (int)sizeof(chunk)) {
    chunk_size = sizeof(chunk);
  }

  bool aborted = false;
  while (pending_stream_file.available() && client_connected) {
    // A held button must start a recording even though loop() is blocked here
    // for the whole transfer.
    if (digitalRead(pin_button) == LOW) {
      aborted = true;
      break;
    }

    int bytes_read = pending_stream_file.read(chunk, chunk_size);
    if (bytes_read > 0) {
      if (!send_notification(connection_id, attribute_handle, chunk,
                             bytes_read)) {
#if DEBUG
        end_reason = "send failed";
#endif
        break;
      }
#if DEBUG
      bytes_sent += (uint32_t)bytes_read;
#endif
      // Sending a chunk proves the session is alive, so a long transfer does
      // not burn the hard deadline while it runs.
      hard_sleep_deadline_milliseconds = millis() + 30000;
    }
  }
#if DEBUG
  if (aborted) {
    end_reason = "button";
  } else if (!client_connected) {
    end_reason = "disconnected";
  }
  DBG("[ble] stream end: %s, %u/%u bytes\r\n", end_reason, bytes_sent,
      file_size);
#endif
  pending_stream_file.close();

  if (aborted) {
    // The connection is left alone here: dropping it (and telling onDisconnect
    // to stay quiet) is record_from_button()'s job, so a button press that does
    // not come from a stream takes exactly the same path.
    DBG("[ble] button pressed during stream, aborting transfer\r\n");
  }
  return aborted;
}

static uint16_t read_battery_millivolts() {
  // Throwaway read to pre-charge the ADC's sample-and-hold capacitor,
  // which otherwise doesn't fully settle through the 180k voltage divider.
  analogRead(pin_battery);
  delayMicroseconds(100);

  uint32_t sum = 0;
  for (int i = 0; i < 10; i++) {
    sum += analogReadMilliVolts(pin_battery);
  }
  // Voltage divider halves the battery voltage, so multiply by 2 to recover it.
  // Non-linear correction for ADC reading low due to 180k source impedance.
  // Correction factor = 1.302 - 0.000065 * raw_mV, i.e. ~1.04 at 4V, ~1.05 at 3.85V.
  uint32_t raw = (sum / 10) * 2;
  uint32_t factor = 13020 - 65 * raw / 100;
  return (uint16_t)(raw * factor / 10000);
}

static const size_t pairing_token_length = 16;
static const char *nvs_namespace = "middle";
static const char *nvs_key_pair_token = "pair_token";

// Reads the stored pairing token from NVS into `out_token`. Returns true if a
// token was found (pendant is claimed), false if absent (unclaimed).
static bool nvs_read_pair_token(uint8_t out_token[pairing_token_length]) {
  nvs_handle_t handle;
  esp_err_t err = nvs_open(nvs_namespace, NVS_READONLY, &handle);
  if (err == ESP_ERR_NVS_NOT_FOUND) {
    return false;
  }
  if (err != ESP_OK) {
    DBG("[ble] nvs_open read failed: %d\r\n", err);
    return false;
  }
  size_t length = pairing_token_length;
  err = nvs_get_blob(handle, nvs_key_pair_token, out_token, &length);
  nvs_close(handle);
  if (err == ESP_ERR_NVS_NOT_FOUND) {
    return false;
  }
  if (err != ESP_OK || length != pairing_token_length) {
    DBG("[ble] nvs_get_blob failed: %d\r\n", err);
    return false;
  }
  return true;
}

// Writes `token` to NVS, claiming the pendant.
static bool nvs_write_pair_token(const uint8_t token[pairing_token_length]) {
  nvs_handle_t handle;
  esp_err_t err = nvs_open(nvs_namespace, NVS_READWRITE, &handle);
  if (err != ESP_OK) {
    DBG("[ble] nvs_open write failed: %d\r\n", err);
    return false;
  }
  err = nvs_set_blob(handle, nvs_key_pair_token, token, pairing_token_length);
  if (err == ESP_OK) {
    err = nvs_commit(handle);
  }
  nvs_close(handle);
  if (err != ESP_OK) {
    DBG("[ble] nvs_set_blob/commit failed: %d\r\n", err);
    return false;
  }
  return true;
}

// Erases the pair token from NVS, unpairing the pendant.
static bool nvs_erase_pair_token() {
  nvs_handle_t handle;
  esp_err_t err = nvs_open(nvs_namespace, NVS_READWRITE, &handle);
  if (err != ESP_OK) {
    DBG("[ble] nvs_open erase failed: %d\r\n", err);
    return false;
  }
  err = nvs_erase_key(handle, nvs_key_pair_token);
  if (err == ESP_OK) {
    err = nvs_commit(handle);
  }
  nvs_close(handle);
  // ESP_ERR_NVS_NOT_FOUND means the key was already absent, which is fine.
  if (err != ESP_OK && err != ESP_ERR_NVS_NOT_FOUND) {
    DBG("[ble] nvs_erase_key/commit failed: %d\r\n", err);
    return false;
  }
  return true;
}

class server_callbacks : public BLEServerCallbacks {
  // The descriptor overload is the only one that names the peer: the NimBLE
  // backend keeps m_connId from the last connect and does not update it on a
  // disconnect, so getConnId() cannot tell which client just left.
  void onConnect(BLEServer *server, ble_gap_conn_desc *descriptor) override {
    uint16_t connection_id = descriptor->conn_handle;
    // A second client is refused before it can touch the session: the
    // authentication flag is global, and m_connId would also start pointing at
    // this peer. The refusal leaves the owner's state alone, so only the
    // owner's disconnect clears it.
    if (client_connected) {
      DBG("[ble] second client, disconnecting\r\n");
      server->disconnect(connection_id);
      return;
    }
    client_connected = true;
    owning_connection_id = connection_id;
    // Logged after the flag is set, so the debug build does not hold the flag
    // back for the length of a serial write: loop() reads it to decide whether
    // it may advertise, and the normal build has no such delay.
    DBG("[ble] connected t=%lu adv=%d\r\n", millis(),
        ble_advertising != nullptr && ble_advertising->isAdvertising());
    // Advertising was stopped for a recording, but a connection can still
    // complete in the window before the stop reaches the controller. Refuse it:
    // a recording that runs with a client attached is exactly what lets a stale
    // File Info reach the phone, which then ACKs a file it never streamed.
    if (recording_in_progress) {
      DBG("[ble] connected during recording, disconnecting\r\n");
      server->disconnect(connection_id);
    }
  }

  void onDisconnect(BLEServer *server, ble_gap_conn_desc *descriptor) override {
    if (descriptor->conn_handle != owning_connection_id) {
      // The refused second client: the session still belongs to the owner.
      DBG("[ble] non-owning disconnect\r\n");
      return;
    }
    owning_connection_id = 0xFFFF;
    client_connected = false;
    connection_authenticated = false;
    command_queue_clear();
    // pending_stream_file and current_stream_path belong to loop(): the file
    // handle is opened, streamed and closed there, and touching it from this
    // callback (the NimBLE host task) races the recorder and the ACK handler.
    // loop() closes a prepared file once client_connected goes false.
    //
    // A recording is running (or is about to start) on the Arduino task. It
    // dropped the link on purpose: advertising must wait until that recording
    // has finished and loop() calls start_ble_if_needed(), and the recording
    // path decides itself whether a sleep is still due. The branch name in the
    // log is the only way to tell which of the three onDisconnect paths ran.
#if DEBUG
    const char *branch = "sleep";
    if (recording_in_progress) {
      branch = "recording";
    } else if (pending_recording_count > 0 || pending_click_count > 0) {
      branch = "keep-awake";
    }
    DBG("[ble] disconnected files=%u clicks=%u recording=%d branch=%s\r\n",
        pending_recording_count, pending_click_count.load(),
        recording_in_progress, branch);
#endif
    if (recording_in_progress) {
      return;
    }
    // Advertising is restarted by loop()'s level-triggered check, which also
    // respects the window; this only decides whether the disconnect ends the
    // session. A pending count keeps the pendant awake on the same window a
    // recording gets.
    if (pending_recording_count == 0 && pending_click_count == 0) {
      sleep_requested = true;
    }
  }
};

class command_callbacks : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic *characteristic,
               ble_gap_conn_desc *descriptor) override {
    // Only the owning connection may touch the session. The handle comes from
    // the descriptor because the NimBLE backend's getConnId() is stale after a
    // disconnect.
    if (descriptor->conn_handle != owning_connection_id) {
      DBG("[ble] command write from non-owner\r\n");
      return;
    }
    String value = characteristic->getValue();
    if (value.length() > 0) {
      command_queue_push((uint8_t)value[0]);
    }
  }
};

class pairing_callbacks : public BLECharacteristicCallbacks {
  void onRead(BLECharacteristic *characteristic) override {
    uint8_t stored_token[pairing_token_length];
    uint8_t status = nvs_read_pair_token(stored_token) ? 0x01 : 0x00;
    characteristic->setValue(&status, 1);
  }

  void onWrite(BLECharacteristic *characteristic,
               ble_gap_conn_desc *descriptor) override {
    if (descriptor->conn_handle != owning_connection_id) {
      DBG("[ble] pairing write from non-owner\r\n");
      return;
    }
    // A connection that raced the advertising stop can still write the token.
    // Never authenticate while the microphone is capturing: loop() cannot
    // refresh File Info then, so an authenticated REQUEST_NEXT + ACK would
    // delete a file the phone never streamed.
    if (recording_in_progress) {
      DBG("[ble] pairing write during recording, disconnecting\r\n");
      ble_server->disconnect(owning_connection_id);
      return;
    }

    String value = characteristic->getValue();
    if ((size_t)value.length() != pairing_token_length) {
      DBG("[ble] pairing write wrong length %d, disconnecting\r\n",
          value.length());
      ble_server->disconnect(owning_connection_id);
      return;
    }

    const uint8_t *written_token = (const uint8_t *)value.c_str();
    uint8_t stored_token[pairing_token_length];
    bool claimed = nvs_read_pair_token(stored_token);

    if (!claimed) {
      if (!nvs_write_pair_token(written_token)) {
        // NVS write failed — disconnect rather than silently grant access.
        ble_server->disconnect(owning_connection_id);
        return;
      }
      DBG("[ble] paired with new token\r\n");
      connection_authenticated = true;
      ble_active_until_milliseconds = millis() + ble_keepalive_milliseconds;
      hard_sleep_deadline_milliseconds = millis() + 30000;
    } else {
      if (memcmp(written_token, stored_token, pairing_token_length) != 0) {
        DBG("[ble] token mismatch, disconnecting\r\n");
        ble_server->disconnect(owning_connection_id);
        return;
      }
      DBG("[ble] token verified\r\n");
      connection_authenticated = true;
      ble_active_until_milliseconds = millis() + ble_keepalive_milliseconds;
      hard_sleep_deadline_milliseconds = millis() + 30000;
    }
  }
};

// A click count is only released to the phone that owns the pendant, and the
// read consumes it: the phone runs the gesture once, not once per read.
class click_count_callbacks : public BLECharacteristicCallbacks {
  void onRead(BLECharacteristic *characteristic,
              ble_gap_conn_desc *descriptor) override {
    uint8_t count = 0;
    if (descriptor->conn_handle != owning_connection_id) {
      DBG("[btn] count read from non-owner\r\n");
    } else if (connection_authenticated) {
      // Exchange rather than load-then-store: a read racing loop()'s finalize
      // must take the old count or the new one, never lose a click between the
      // two steps.
      count = pending_click_count.exchange(0);
      DBG("[btn] read count %u\r\n", count);
    } else {
      // Reading 0 without clearing keeps the click for the authenticated
      // session instead of revealing it to an unpaired connection.
      DBG("[btn] count read rejected, not authenticated\r\n");
    }
    characteristic->setValue(&count, 1);
  }
};

static void init_ble() {
  BLEDevice::init("Middle");
  // 0 dBm instead of the previous +9 dBm. The pendant is worn within a metre
  // or two of the phone, so the extra range bought nothing, while the higher
  // transmit peaks sag a small (80 to 100 mAh) battery that is close to empty.
  // Raise this again if syncs start failing with the phone in a pocket: the
  // body absorbs 2.4 GHz well.
  BLEDevice::setPower(ESP_PWR_LVL_N0, ESP_BLE_PWR_TYPE_ADV);
  BLEDevice::setPower(ESP_PWR_LVL_N0, ESP_BLE_PWR_TYPE_DEFAULT);
  BLEDevice::setMTU(517);
  ble_server = BLEDevice::createServer();
  ble_server->setCallbacks(new server_callbacks());

  BLEService *service = ble_server->createService(service_uuid);
  file_count_characteristic = service->createCharacteristic(
      characteristic_file_count_uuid, BLECharacteristic::PROPERTY_READ);
  file_info_characteristic = service->createCharacteristic(
      characteristic_file_info_uuid, BLECharacteristic::PROPERTY_READ);
  audio_data_characteristic = service->createCharacteristic(
      characteristic_audio_data_uuid, BLECharacteristic::PROPERTY_NOTIFY);

  BLECharacteristic *command_characteristic = service->createCharacteristic(
      characteristic_command_uuid, BLECharacteristic::PROPERTY_WRITE);
  command_characteristic->setCallbacks(new command_callbacks());

  voltage_characteristic = service->createCharacteristic(
      characteristic_voltage_uuid, BLECharacteristic::PROPERTY_READ);
  uint16_t initial_voltage = 0;
  voltage_characteristic->setValue(initial_voltage);

  pairing_characteristic = service->createCharacteristic(
      characteristic_pairing_uuid,
      BLECharacteristic::PROPERTY_READ | BLECharacteristic::PROPERTY_WRITE);
  pairing_characteristic->setCallbacks(new pairing_callbacks());

  click_count_characteristic = service->createCharacteristic(
      characteristic_click_count_uuid, BLECharacteristic::PROPERTY_READ);
  click_count_characteristic->setCallbacks(new click_count_callbacks());
  uint8_t initial_click_count = 0;
  click_count_characteristic->setValue(&initial_click_count, 1);

  update_file_count();
  uint32_t file_size = 0;
  file_info_characteristic->setValue(file_size);

  service->start();
  ble_advertising = BLEDevice::getAdvertising();
  ble_advertising->addServiceUUID(service_uuid);
  ble_advertising->setScanResponse(true);
}

static bool ble_initialized = false;

static void start_ble_if_needed() {
  update_file_count();
  bool anything_pending =
      pending_recording_count > 0 || pending_click_count > 0;
  DBG("[ble] start_ble_if_needed: %u files, %u clicks, advertising=%d\r\n",
      pending_recording_count, pending_click_count.load(), anything_pending);
  if (anything_pending) {
    if (!ble_initialized) {
      init_ble();
      ble_initialized = true;
    }
    uint16_t millivolts = read_battery_millivolts();
    voltage_characteristic->setValue(millivolts);
    DBG("[bat] Battery: %u mV\r\n", millivolts);
    start_ble_advertising();
  }
}

// Button gestures.
//
// Presses are counted from the pin interrupt rather than from loop(): loop()
// blocks for the whole of a recording, for every file create/delete and for
// each LittleFS scan, and a tap that starts and ends inside one of those
// blocks would otherwise be lost. Every press still starts a recording from
// loop()'s poll, so the interrupt only decides afterwards what the phone is
// told: a tap is a click, and a press of 400 ms or more is not.
//
// The interrupt is deliberately stateless: it pushes every edge with its time
// and the level it found in the pad register, and loop() owns the debounce and
// the press state. Splitting that state between the two was what let the
// interrupt's idea of the button disagree with the pin, and a disagreement
// could block a finalize or a sleep forever.
//
// The handler runs from IRAM because LittleFS erases pages with the flash
// cache disabled. Anything it touches therefore has to be in DRAM, so it reads
// the pad register directly instead of digitalRead() and keeps its constants
// in .dram1: both digitalRead() and .rodata live in flash and would fault. It
// also reads esp_timer_get_time() rather than millis(): this core puts millis()
// in flash, and the timer is the only clock the interrupt can reach.
static const uint32_t button_debounce_microseconds = 30000;
static const uint32_t button_gpio_mask DRAM_ATTR = 1u << pin_button;
static const size_t button_edge_capacity DRAM_ATTR = 16;

static const uint32_t click_maximum_milliseconds = 400;
static const uint32_t click_gap_milliseconds = 400;
static const uint8_t click_sequence_maximum = 3;

struct button_edge {
  uint32_t microseconds;
  bool level_high;
};

// Lock-free single-producer (interrupt) single-consumer (loop()) queue of
// edges. The interrupt and loop() run on the same core, which is why the
// indexes can be plain volatiles.
static button_edge button_edges[button_edge_capacity];
static volatile size_t button_edge_head = 0;
static volatile size_t button_edge_tail = 0;

// loop()'s view of the button, reconstructed from those edges. The press start
// is the only part a lone level cannot give, and it is what turns a release
// into a click or a hold.
static bool button_down = false;
static uint32_t button_press_started_microseconds = 0;
static uint32_t button_last_edge_microseconds = 0;

// Clicks counted in the gesture that is still open and the time after which it
// is final: the release of its last click plus the gap. The discard flag
// swallows clicks after a fourth one.
static uint8_t click_sequence_count = 0;
static bool click_discard = false;
static uint32_t click_sequence_deadline_microseconds = 0;

static void IRAM_ATTR button_isr(void *) {
  size_t next_tail = (button_edge_tail + 1) % button_edge_capacity;
  if (next_tail == button_edge_head) {
    // A full queue drops this edge. loop() reconciles against the live pin
    // after every drain, so a dropped edge costs accuracy, never a stuck
    // state. Nothing may be logged from here: Serial lives in flash and would
    // fault with the cache off.
    return;
  }
  button_edges[button_edge_tail].microseconds = (uint32_t)esp_timer_get_time();
  button_edges[button_edge_tail].level_high =
      (REG_READ(GPIO_IN_REG) & button_gpio_mask) != 0;
  button_edge_tail = next_tail;
}

// Installs the handler with ESP_INTR_FLAG_IRAM instead of using
// attachInterrupt(): this core is built without CONFIG_ARDUINO_ISR_IRAM, so
// attachInterrupt() registers the handler as a non-IRAM interrupt that the
// flash driver masks for the whole of every page write and erase. A tap made
// while a recording is being written would be hidden by the cache being off,
// which is exactly the case the interrupt exists for. Nothing else in the
// firmware uses the GPIO interrupt service.
static void install_button_interrupt() {
  esp_err_t err = gpio_install_isr_service(ESP_INTR_FLAG_IRAM);
  if (err != ESP_OK && err != ESP_ERR_INVALID_STATE) {
    DBG("[btn] gpio isr service install failed: %d\r\n", err);
    return;
  }
  gpio_set_intr_type((gpio_num_t)pin_button, GPIO_INTR_ANYEDGE);
  err = gpio_isr_handler_add((gpio_num_t)pin_button, button_isr, nullptr);
  if (err != ESP_OK) {
    DBG("[btn] button interrupt add failed: %d\r\n", err);
  }
}

// Hands the open gesture's count to the phone. The count waits in RAM until an
// authenticated read collects it. The keepalive window is refreshed even when
// start_ble_if_needed() skips advertising for a connected client, so that
// client still has time to read the count before an idle sleep.
static void finalize_click_sequence() {
  uint8_t count = click_sequence_count;
  click_sequence_count = 0;
  pending_click_count = count;
  // A disconnect can have requested a sleep while the gesture was still open.
  // Delivering the count needs the same BLE window a recording gets, so the
  // request is dropped here exactly as record_from_button() does after a save.
  sleep_requested = false;
  ble_active_until_milliseconds = millis() + ble_keepalive_milliseconds;
  DBG("[btn] %u clicks\r\n", count);
  start_ble_if_needed();
}

// Applies one completed press. A press that began more than the gap after the
// previous release starts a fresh gesture: the open count is delivered and a
// discard ends, even when both presses were drained together.
static void handle_button_press(uint32_t started_microseconds,
                                uint32_t duration_microseconds) {
  // The deadline is the previous release plus the gap.
  if ((int32_t)(started_microseconds - click_sequence_deadline_microseconds) >
      0) {
    if (click_sequence_count > 0) {
      finalize_click_sequence();
    }
    click_discard = false;
  }

  if (duration_microseconds >= click_maximum_milliseconds * 1000) {
    // A hold is not a click, and it also drops the clicks counted before it.
    DBG("[btn] press %lu ms, sequence dropped\r\n",
        (unsigned long)(duration_microseconds / 1000));
    click_sequence_count = 0;
  } else if (click_discard) {
    DBG("[btn] click swallowed\r\n");
  } else if (click_sequence_count >= click_sequence_maximum) {
    // The phone has three slots, so a fourth click drops the gesture. The
    // discard state swallows the rest until a real gap with no press.
    DBG("[btn] more than %u clicks, sequence dropped\r\n",
        click_sequence_maximum);
    click_sequence_count = 0;
    click_discard = true;
  } else {
    click_sequence_count++;
    DBG("[btn] click %u (%lu ms)\r\n", click_sequence_count,
        (unsigned long)(duration_microseconds / 1000));
  }

  // Every release, including a swallowed click, restarts the gap: the discard
  // has to last until 400 ms pass with no press at all.
  click_sequence_deadline_microseconds =
      started_microseconds + duration_microseconds +
      click_gap_milliseconds * 1000;
}

// Delivers the open count 400 ms after its last release.
static void process_click_sequence(uint32_t now_microseconds) {
  if (click_sequence_count == 0 || button_down) {
    return;
  }
  if ((int32_t)(now_microseconds - click_sequence_deadline_microseconds) < 0) {
    return;
  }
  finalize_click_sequence();
}

// Turns the queued edges into presses, in order, with the debounce applied
// here rather than in the interrupt. Afterwards the state is reconciled
// against the live pin: an edge can be dropped when the queue is full or
// skipped by the debounce, and a press that existed only in loop()'s state
// would block finalize and sleep forever.
static void process_button_edges() {
  while (button_edge_head != button_edge_tail) {
    uint32_t microseconds = button_edges[button_edge_head].microseconds;
    bool level_high = button_edges[button_edge_head].level_high;
    button_edge_head = (button_edge_head + 1) % button_edge_capacity;

    // The debounce is measured against the previous physical edge, so a bounce
    // train keeps resetting it and only the last edge of the train can change
    // the state. The edge time is kept even when it is ignored: it is the best
    // estimate of when the pin last moved if a release edge is missed.
    bool debounced =
        button_last_edge_microseconds != 0 &&
        microseconds - button_last_edge_microseconds <
            button_debounce_microseconds;
    button_last_edge_microseconds = microseconds;
    if (debounced || level_high != button_down) {
      continue;
    }
    if (!level_high) {
      button_down = true;
      button_press_started_microseconds = microseconds;
      continue;
    }
    button_down = false;
    handle_button_press(button_press_started_microseconds,
                        microseconds - button_press_started_microseconds);
  }

  uint32_t now_microseconds = (uint32_t)esp_timer_get_time();
  bool pin_high = digitalRead(pin_button) == HIGH;
  if (button_down && pin_high) {
    // The release edge was dropped or debounced away. Assume it happened at
    // the last edge, but never before the press started.
    uint32_t released_microseconds = button_last_edge_microseconds;
    if ((int32_t)(released_microseconds -
                  button_press_started_microseconds) <= 0) {
      released_microseconds = now_microseconds;
    }
    button_down = false;
    handle_button_press(button_press_started_microseconds,
                        released_microseconds -
                            button_press_started_microseconds);
  } else if (!button_down && !pin_high) {
    // The press edge was dropped. Start the press now; its release is still
    // measured against the live pin.
    button_down = true;
    button_press_started_microseconds = now_microseconds;
  }
  process_click_sequence(now_microseconds);
}

// True while the button can still produce a click count: an edge or a press
// loop() has not consumed, an open count, or a pin that has gone LOW since the
// last drain. Deep sleep must not cut any of those short. A discard only
// decides classification and a finalized count only gets the BLE keepalive
// window, so neither holds sleep off.
static bool button_busy() {
  return button_edge_head != button_edge_tail || button_down ||
         click_sequence_count > 0 || digitalRead(pin_button) == LOW;
}

// Records from a button press and brings the BLE window back up afterwards.
//
// A recording and a BLE connection must never overlap: while loop() records it
// cannot refresh File Info, so the phone reads a stale value and may ACK (and
// have the pendant delete) a file it never streamed. Advertising is stopped and
// any live link is dropped before the microphone starts, then the pendant
// re-advertises only once the file is saved. The deauthentication happens on
// this task so a command already in the queue, or one arriving on the dying
// link, is rejected when loop() pops it.
//
// A saved recording clears any pending sleep request because it may have been
// raised by a disconnect while the recording was in progress; without the
// clear, loop() would deep sleep right after start_ble_if_needed() and the new
// recording would wait for another button press.
static void record_from_button() {
  recording_in_progress = true;
  if (ble_advertising != nullptr) {
    ble_advertising->stop();
  }
  if (client_connected) {
    connection_authenticated = false;
    DBG("[ble] disconnecting client for recording\r\n");
    ble_server->disconnect(owning_connection_id);
  }

  bool saved = record_and_save();
  if (saved) {
    sleep_requested = false;
  }
  start_ble_if_needed();
  recording_in_progress = false;
}

void setup() {
  set_status_led_off();

#if DEBUG
  Serial.begin(115200);
#endif

  pinMode(pin_button, INPUT_PULLUP);
  // Counting presses starts before the NVS and LittleFS work below: a tap that
  // begins and ends during them is never seen by loop()'s 20 ms poll.
  install_button_interrupt();
  esp_sleep_wakeup_cause_t wakeup_cause = esp_sleep_get_wakeup_cause();
  DBG("[sleep] wake cause %d\r\n", (int)wakeup_cause);
  // The press that woke the pendant started before this code ran, so no edge
  // exists for it. Seed loop()'s initial state: a press still down started at
  // boot, and one already released during an EXT0 wake is a completed click.
  // Interrupts are armed already, so an edge in this race window is reconciled
  // against the pin by loop() like any other.
  uint32_t boot_microseconds = (uint32_t)esp_timer_get_time();
  if (digitalRead(pin_button) == LOW) {
    button_down = true;
    button_press_started_microseconds = boot_microseconds;
  } else if (wakeup_cause == ESP_SLEEP_WAKEUP_EXT0) {
    DBG("[btn] wake press released during boot\r\n");
    click_sequence_count = 1;
    click_sequence_deadline_microseconds =
        boot_microseconds + click_gap_milliseconds * 1000;
  }
  // Release the GPIO hold set in enter_deep_sleep() before reconfiguring the
  // pin. If the hold is still active, pinMode() fights the latched state.
  gpio_hold_dis((gpio_num_t)pin_mic_power);
  gpio_deep_sleep_hold_dis();
  pinMode(pin_mic_power, OUTPUT);
  digitalWrite(pin_mic_power, LOW);

  // NVS must be initialized before any NVS reads, including the pairing token
  // check in init_ble(). nvs_flash_init() is safe to call on every boot.
  nvs_flash_init();

  configure_button_wakeup();

  if (wakeup_cause != ESP_SLEEP_WAKEUP_EXT0 &&
      wakeup_cause != ESP_SLEEP_WAKEUP_EXT1) {
    enter_deep_sleep("boot without button wake");
  }

  remove_empty_recordings();

  // A press still down at boot still records as it always did; the seeded
  // press start means a release under 400 ms becomes a click instead.
  if (digitalRead(pin_button) == LOW) {
    record_and_save();
  }
}

void loop() {
  set_status_led_off();
  static int last_button_state = HIGH;
  static bool initial_ble_check_done = false;
#if DEBUG
  static unsigned long last_heartbeat_milliseconds = 0;
#endif

  // After the first recording in setup(), we enter loop with the button
  // already released. Check once whether there are files to sync.
  if (!initial_ble_check_done) {
    initial_ble_check_done = true;
    start_ble_if_needed();
  }

  int button_state = digitalRead(pin_button);

  // Sampled at the top of the iteration so a hung loop shows up as a missing
  // heartbeat rather than a repeated one.
#if DEBUG
  if (millis() - last_heartbeat_milliseconds >= 2000) {
    last_heartbeat_milliseconds = millis();
    // The stack's own view of advertising: a pendant that advertises while a
    // client is connected lets the phone start session after session on one
    // link, and nothing else in this line shows it.
    bool advertising =
        ble_advertising != nullptr && ble_advertising->isAdvertising();
    if (hard_sleep_deadline_milliseconds == 0) {
      DBG("[loop] hb cli=%d auth=%d sleep=%d files=%u ble=%d btn=%d rec=%d "
          "q=%d adv=%d deadline=none\r\n",
          client_connected, connection_authenticated, sleep_requested,
          pending_recording_count, ble_window_active(), button_state,
          recording_in_progress, command_queue_head != command_queue_tail,
          advertising);
    } else {
      DBG("[loop] hb cli=%d auth=%d sleep=%d files=%u ble=%d btn=%d rec=%d "
          "q=%d adv=%d deadline=%ld\r\n",
          client_connected, connection_authenticated, sleep_requested,
          pending_recording_count, ble_window_active(), button_state,
          recording_in_progress, command_queue_head != command_queue_tail,
          advertising, (long)(hard_sleep_deadline_milliseconds - millis()));
    }
  }
#endif

  // Consume every edge (and debounce, press and gesture state) before the
  // press poll, so a press that started a new gesture is split off before
  // record_from_button() blocks the loop for the recording.
  process_button_edges();

  // prepare_current_file() keeps the handle open for the stream to consume. If
  // the client leaves before asking for it, loop() closes it: only this task
  // may touch the handle, so the disconnect callback must not.
  if (!client_connected && pending_stream_file) {
    pending_stream_file.close();
  }

  if (button_state != last_button_state) {
    last_button_state = button_state;
    if (button_state == LOW) {
      DBG("[btn] pressed\r\n");
      record_from_button();
    }
  }

  uint8_t command;
  while ((command = command_queue_pop()) != 0) {
    DBG("[ble] command 0x%02x auth=%d\r\n", command,
        connection_authenticated);
    if (!connection_authenticated) {
      DBG("[ble] command rejected, not authenticated\r\n");
      continue;
    }
    // Every authenticated command proves the session is alive, so it pushes the
    // hard deadline out. Unauthenticated traffic must never extend it (see
    // ensure_advertising(), which restarts advertising without touching it).
    hard_sleep_deadline_milliseconds = millis() + 30000;
    if (command == command_request_next) {
      prepare_current_file();
    } else if (command == command_start_stream) {
      if (stream_prepared_file()) {
        // The press happened after button_state was sampled, so record here
        // instead of waiting for the next iteration: that stale HIGH would let
        // the already-expired hard deadline deep sleep the device with the
        // button still held.
        last_button_state = LOW;
        record_from_button();
        break;
      }
    } else if (command == command_ack_received) {

      // Close any file handle left open by prepare_current_file(). When the
      // client skips START_STREAM (e.g. because the file was 0 bytes),
      // stream_prepared_file() is never called and the handle leaks — which
      // prevents LittleFS.remove() from deleting the file.
      if (pending_stream_file) {
        pending_stream_file.close();
      }

      String path_to_delete = current_stream_path;
      if (path_to_delete.length() == 0) {
        path_to_delete = next_recording_path();
      }

      if (path_to_delete.length() == 0) {
      } else {
        bool removed = LittleFS.remove(path_to_delete);
        DBG("[ble] remove %s: %s\r\n",
            path_to_delete.c_str(), removed ? "OK" : "FAILED");
        if (removed) {
          current_stream_path = "";
        }
      }
      update_file_count();
    } else if (command == command_sync_done) {
      // The phone has nothing more to ask, so the pendant ends the session
      // itself. Android keeps the link for a 4 second idle timer after the app
      // lets go of it, and the pendant would stay awake for all of it.
      // Dropping the link, rather than sleeping with it still up, tells the
      // phone at once: a deep sleep leaves it holding a dead link until the
      // 5 second supervision timeout, and a recording made in that time fails
      // its first sync attempt. onDisconnect() decides what follows, so a
      // click or a file that arrived during the session still gets its window.
      //
      // The disconnect only requests the teardown; onDisconnect() runs later
      // on the NimBLE host task. Deauthenticating here, as a recording does,
      // rejects any command still queued or arriving on the dying link, so
      // nothing can delete a file or push the hard deadline out after the
      // session is over.
      DBG("[ble] sync done, disconnecting client\r\n");
      connection_authenticated = false;
      ble_server->disconnect(owning_connection_id);
    } else if (command == command_enter_bootloader) {
      // Set the ROM download mode flag before restarting so the bootloader
      // stays in USB/UART download mode rather than booting the application.
      // This allows flashing without physical access to the boot button.
      REG_WRITE(RTC_CNTL_OPTION1_REG, RTC_CNTL_FORCE_DOWNLOAD_BOOT);
      esp_restart();
    } else if (command == command_erase_pair_token) {
      DBG("[ble] erasing pair token\r\n");
      // Close any open stream handle before erasing — LittleFS.remove() fails
      // on a file that still has an open handle.
      if (pending_stream_file) {
        pending_stream_file.close();
      }
      current_stream_path = "";
      if (!nvs_erase_pair_token()) {
        // Do not delete recordings if the token erase failed — that would leave
        // the pendant in a state where recordings are gone but it is still paired.
        DBG("[ble] aborting erase: token erase failed\r\n");
      } else {
        DBG("[flash] deleting all recordings\r\n");
        if (ensure_littlefs_ready()) {
          // Loop until no recordings remain, collecting paths before deleting to
          // avoid modifying the filesystem while iterating (same pattern as
          // remove_empty_recordings). One pass may not be enough if there are
          // more recordings than the buffer can hold.
          bool found = true;
          while (found) {
            found = false;
            File root = LittleFS.open("/");
            File entry = root.openNextFile();
            String to_remove[32];
            int remove_count = 0;
            while (entry && remove_count < 32) {
              String name = String(entry.name());
              if (parse_recording_id(name) >= 0) {
                to_remove[remove_count++] = normalize_path(entry.name());
                found = true;
              }
              entry = root.openNextFile();
            }
            for (int i = 0; i < remove_count; i++) {
              bool removed = LittleFS.remove(to_remove[i]);
              DBG("[flash] remove %s: %s\r\n", to_remove[i].c_str(), removed ? "OK" : "FAILED");
            }
          }
          update_file_count();
        }
      }
      DBG("[ble] disconnecting after erase\r\n");
      ble_server->disconnect(owning_connection_id);
    }
  }

  // Advertising is restarted here rather than from the connect, disconnect and
  // recording paths, so none of those has to win a race to hand it back.
  ensure_advertising();

  // A press or a gesture that can still become a click must not be cut short
  // by either sleep path. A finalized count is offered for its keepalive
  // window and neither path may end that early; the hard deadline is still the
  // absolute bound, because a click is not worth staying awake for.
  bool click_delivery_pending =
      pending_click_count > 0 && ble_window_active();

  if (!button_busy() && hard_sleep_deadline_milliseconds != 0 &&
      (long)(millis() - hard_sleep_deadline_milliseconds) >= 0) {
    enter_deep_sleep("hard deadline expired");
  }

  if (!button_busy() && !click_delivery_pending &&
      (sleep_requested ||
       (!client_connected && command_queue_head == command_queue_tail &&
        !ble_window_active()))) {
    sleep_requested = false;
    enter_deep_sleep("idle");
  }

  delay(20);
}
