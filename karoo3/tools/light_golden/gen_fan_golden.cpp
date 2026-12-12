// Golden traces for the Kotlin port of the Homewind fan logic (Homewind Light).
//
// Builds against the Homewind firmware's src/core/FanBlend.h (the control law itself) and
// writes, per scenario and second, the inputs, the FanBlend output and the fan command state.
// The Kotlin unit tests FanBlendGoldenTest and FanControlGoldenTest replay the file.
//
//   c++ -std=c++17 -Wall -Wextra -Werror -I<Homewind>/src/core gen_fan_golden.cpp -o gen
//   ./gen > ../../app/src/test/resources/light/fan_golden.txt
//
// What is the firmware and what is not:
// - FanBlend (the control law) is the firmware's own header, compiled unchanged.
// - HostAdapter below is a HAND TRANSCRIPTION of the command stage of the firmware's
//   FanHRAdapter.cpp (loop, updateGlobalTarget, applyControl, sendTargets, blendLoop), with the
//   fan bus replaced by one fan that acknowledges at once. FanHRAdapter.cpp itself needs Arduino
//   and is not compiled here. The traces therefore prove firmware parity for FanBlend; for the
//   command stage they prove that the Kotlin port agrees with this transcription. The HR model, the power profiles and
// the scenarios come from tests/fan_blend_test.cpp.

#include "FanBlend.h"

#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

using namespace hw;

static constexpr uint8_t kMaxPct = 95;           // HW_FAN_MAX_SPEED_PERCENT
static constexpr int kSmoothN = 5;               // FANHR_SMOOTH_N
static constexpr int kDeadband = 3;              // SPEED_DEADBAND_PERCENT
static constexpr uint32_t kIntervalMs = 3000;    // FANHR_UPDATE_INTERVAL_MS
static constexpr uint32_t kReassertMs = 10000;   // FANHR_FAILSAFE_REASSERT_MS
static constexpr uint32_t kT0 = 0xFFFD0000u;     // millis() wraps about 196 s into every ride
static constexpr int kNoHr = -1;

struct Settings {
  FanMode mode = FanMode::Pure;
  uint16_t minHr = 110;
  uint16_t maxHr = 170;
  uint16_t ftpW = 250;
  int8_t cooldown = 0;
  bool powerConfigured = true;
};

class HostAdapter {
 public:
  FanBlend blend;
  FanBlendOutput blendOut;
  FanBlendInput lastIn;
  bool sentOn = false;   // _lastSentPowerOn
  uint8_t sentPct = 0;   // _lastSentSpeedPct
  int commands = 0;      // commands sent in this loop
  bool forcedOff = false;

  void onHeartRateSample(uint16_t hr) {
    if (hr < 30 || hr > 250) return;
    _hrValid = true;
    _everHadHr = true;
    _hrBuf[_hrIndex] = hr;
    _hrIndex = (_hrIndex + 1) % kSmoothN;
    if (_hrCount < kSmoothN) _hrCount++;
    uint32_t sum = 0;
    for (uint8_t i = 0; i < _hrCount; i++) sum += _hrBuf[i];
    _hrUsed = static_cast<uint16_t>((sum + _hrCount / 2) / _hrCount);
  }

  void onHeartRateDisconnected() {
    _hrValid = false;
    _hrUsed = 0;
    _hrCount = 0;
    _hrIndex = 0;
    memset(_hrBuf, 0, sizeof(_hrBuf));
    _globalTargetPower = false;
    _globalTargetSpeedPct = 0;
    _maxSpeedLatch = false;
  }

  void onPowerSample(int32_t watts, uint32_t sampleMs, uint16_t ftp) {
    if (watts < 0 || watts > kFanMaxPlausibleW) return;
    blend.onPowerSample(sampleMs, watts, ftp);
    _powerSampleMs = sampleMs;
    _powerSampleValid = true;
  }

  void onCadenceSample(uint16_t rpm, uint32_t sampleMs) { blend.onCadence(sampleMs, rpm); }

  void loop(uint32_t nowMs, const Settings& s) {
    commands = 0;
    forcedOff = false;
    if (s.minHr != _rangeMin || s.maxHr != _rangeMax) {
      if (_rangeMax != 0) {
        _sendNow = true;
        blend.releaseHold();
      }
      _rangeMin = s.minHr;
      _rangeMax = s.maxHr;
    }
    if (blendLoop(nowMs, s)) return;
    if (!_hrValid) {
      if (!_failsafeChecked || nowMs - _lastFailsafeCheck >= 5000) {
        _failsafeChecked = true;
        _lastFailsafeCheck = nowMs;
        applyControl(nowMs);
      }
      return;
    }
    updateGlobalTarget(s);
    applyControl(nowMs);
  }

 private:
  void setPowerAll(bool on) {
    commands++;
    sentOn = on;
    if (!on) sentPct = 0;
    _switchedOn = on;
  }
  void setSpeedAll(uint8_t pct) {
    commands++;
    sentPct = pct;
    if (pct == kMaxPct) _maxSpeedLatch = true;
  }
  void powerOffAll() {
    setPowerAll(false);
    forcedOff = true;
  }

  void updateGlobalTarget(const Settings& s) {
    const uint16_t minHR = s.minHr, maxHR = s.maxHr;
    if (!_hrValid || _hrUsed == 0) {
      _globalTargetPower = false;
      _globalTargetSpeedPct = 0;
      return;
    }
    if (_hrUsed < minHR) {
      _globalTargetPower = false;
      _globalTargetSpeedPct = 0;
    } else if (_hrUsed >= minHR && _hrUsed <= maxHR) {
      int32_t speed = ((int32_t)(_hrUsed - minHR) * (int32_t)kMaxPct) / (maxHR - minHR);
      if (speed < 0) speed = 0;
      if (speed > (int32_t)kMaxPct) speed = (int32_t)kMaxPct;
      _globalTargetPower = true;
      _globalTargetSpeedPct = static_cast<uint8_t>((speed == 0) ? 1 : speed);
    } else {
      _globalTargetPower = true;
      _globalTargetSpeedPct = kMaxPct;
    }
  }

  void applyControl(uint32_t nowMs) {
    if (!_hrValid) {
      if (_lastHrValidState != _hrValid) {
        _lastHrValidState = _hrValid;
        if (_pureEverHadHr) {
          powerOffAll();
          _reassertPending = true;
          _reassertSent = false;
          _disconnectAtMs = nowMs;
        } else {
          _reassertPending = false;
          _reassertSent = false;
          _disconnectAtMs = 0;
        }
      } else if (_reassertPending && !_reassertSent) {
        if (nowMs - _disconnectAtMs >= kReassertMs) {
          powerOffAll();
          _reassertSent = true;
          _reassertPending = false;
        }
      }
      return;
    }
    if (_lastHrValidState != _hrValid) {
      _lastHrValidState = _hrValid;
      _pureEverHadHr = true;
      _reassertPending = false;
      _reassertSent = false;
      _disconnectAtMs = 0;
    }
    sendTargets(nowMs);
  }

  void sendTargets(uint32_t nowMs) {
    if (!_sendNow && _controlValid && nowMs - _lastControlMs < kIntervalMs) return;
    _sendNow = false;
    _controlValid = true;
    _lastControlMs = nowMs;
    bool needsPowerUpdate = false;
    bool needsSpeedUpdate = false;
    const uint8_t targetSpeed = (_globalTargetSpeedPct == 0) ? 1 : _globalTargetSpeedPct;
    if (!_globalTargetPower) {
      if (sentOn) needsPowerUpdate = true;
    } else {
      if (!sentOn) needsPowerUpdate = true;
      int16_t speedDiff = static_cast<int16_t>(_globalTargetSpeedPct) - static_cast<int16_t>(sentPct);
      if (speedDiff < 0) speedDiff = -speedDiff;
      const uint8_t deadband = (_globalTargetSpeedPct <= 3 || sentPct <= 3) ? 1 : kDeadband;
      if (speedDiff >= deadband) needsSpeedUpdate = true;
    }
    if (needsPowerUpdate) setPowerAll(_globalTargetPower);
    if (_globalTargetPower && needsSpeedUpdate) {
      if (targetSpeed == kMaxPct && _maxSpeedLatch) return;
      if (targetSpeed < kMaxPct && _maxSpeedLatch) _maxSpeedLatch = false;
      setSpeedAll(targetSpeed);
    }
  }

  bool blendLoop(uint32_t nowMs, const Settings& s) {
    const FanMode mode = s.mode;
    if (mode != _fanMode) {
      if (mode != FanMode::Pure) {
        blend.seed(sentOn, sentPct, kMaxPct);
      } else {
        _lastHrValidState = _hrValid;
        _pureEverHadHr = _everHadHr;
        _reassertPending = false;
        _reassertSent = false;
        if (!_hrValid && _switchedOn) powerOffAll();
      }
      _fanMode = mode;
    }
    if (_powerSampleValid &&
        static_cast<int32_t>(nowMs - _powerSampleMs) > static_cast<int32_t>(kBikeStaleMs)) {
      _powerSampleValid = false;
    }
    FanBlendInput in;
    in.mode = mode;
    in.ftpW = s.ftpW;
    in.minHr = s.minHr;
    in.maxHr = s.maxHr;
    in.maxPct = kMaxPct;
    in.cooldown = s.cooldown;
    in.hrValid = _hrValid && _hrUsed > 0;
    in.hrUsed = _hrUsed;
    if (mode == FanMode::Hybrid) in.powerConfigured = s.powerConfigured;
    in.powerFresh = _powerSampleValid;
    lastIn = in;
    blendOut = blend.update(nowMs, in);
    if (mode == FanMode::Pure) return false;
    if (blendOut.failsafe) {
      _globalTargetPower = false;
      _globalTargetSpeedPct = 0;
      if (blendOut.failsafeEntered) {
        _blendReassertPending = false;
        if (_everHadHr || _switchedOn) {
          powerOffAll();
          _blendReassertPending = true;
          _blendFailsafeMs = nowMs;
        }
      } else if (_blendReassertPending && nowMs - _blendFailsafeMs >= kReassertMs) {
        powerOffAll();
        _blendReassertPending = false;
      }
      return true;
    }
    _blendReassertPending = false;
    _globalTargetPower = blendOut.on;
    _globalTargetSpeedPct = blendOut.on ? blendOut.pct : 0;
    sendTargets(nowMs);
    return true;
  }

  uint16_t _hrBuf[kSmoothN] = {};
  uint8_t _hrCount = 0, _hrIndex = 0;
  bool _hrValid = false;
  uint16_t _hrUsed = 0;
  bool _everHadHr = false;
  uint32_t _lastControlMs = 0;
  bool _controlValid = false;
  bool _globalTargetPower = false;
  uint8_t _globalTargetSpeedPct = 0;
  uint16_t _rangeMin = 0, _rangeMax = 0;
  bool _sendNow = false;
  bool _maxSpeedLatch = false;
  bool _lastHrValidState = true;
  bool _pureEverHadHr = false;
  bool _reassertPending = false, _reassertSent = false;
  uint32_t _disconnectAtMs = 0;
  uint32_t _lastFailsafeCheck = 0;
  bool _failsafeChecked = false;
  FanMode _fanMode = FanMode::Pure;
  uint32_t _powerSampleMs = 0;
  bool _powerSampleValid = false;
  bool _switchedOn = false;
  bool _blendReassertPending = false;
  uint32_t _blendFailsafeMs = 0;
};

// HR = 95 + 70 × P/FTP, 8 s delay, τ 60 s up / 120 s down (tests/fan_blend_test.cpp).
class HrModel {
 public:
  int step(double w) {
    buf_.push_back(w);
    const double pd = buf_.front();
    buf_.erase(buf_.begin());
    const double target = 95.0 + 70.0 * std::fmin(pd, 1.2 * 250) / 250;
    const double tau = target > hr_ ? 60.0 : 120.0;
    hr_ += (target - hr_) * (1.0 - std::exp(-1.0 / tau));
    return static_cast<int>(hr_ + 0.5);
  }

 private:
  std::vector<double> buf_ = std::vector<double>(8, 0.0);
  double hr_ = 95.0;
};

struct Row {
  Settings s;
  bool sample = true;  // a power sample arrives this second
  int watts = 0;
  int hr = kNoHr;
  int cadence = 0;
};

static void run(const char* name, const std::vector<Row>& scenario) {
  HostAdapter a;
  bool hadHr = false;
  std::printf("# %s\n", name);
  // Row -1: the firmware's first loops run before any sensor is connected.
  std::vector<Row> rows;
  Row boot;
  boot.s = scenario.front().s;
  boot.sample = false;
  rows.push_back(boot);
  rows.insert(rows.end(), scenario.begin(), scenario.end());
  for (size_t i = 0; i < rows.size(); i++) {
    const Row& r = rows[i];
    const int t = static_cast<int>(i) - 1;
    const uint32_t now = kT0 + static_cast<uint32_t>(t) * 1000u;
    if (r.sample) a.onPowerSample(r.watts, now, r.s.ftpW);
    if (r.cadence > 0) a.onCadenceSample(static_cast<uint16_t>(r.cadence), now);
    if (r.hr == kNoHr) {
      if (hadHr) a.onHeartRateDisconnected();
      hadHr = false;
    } else {
      a.onHeartRateSample(static_cast<uint16_t>(r.hr));
      hadHr = true;
    }
    a.loop(now, r.s);
    const FanBlendOutput& o = a.blendOut;
    // t mode min max ftp cooldown pconf | sample watts hr cad | hrValid hrUsed fresh |
    // failsafe entered on pct dominant effective reason power | sentOn sentPct commands forcedOff
    std::printf("%d %d %d %d %d %d %d | %d %d %d %d | %d %d %d | %d %d %d %d %d %d %d %d | %d %d %d %d\n", t,
                static_cast<int>(r.s.mode), r.s.minHr, r.s.maxHr, r.s.ftpW, r.s.cooldown, r.s.powerConfigured ? 1 : 0,
                r.sample ? 1 : 0, r.watts, r.hr, r.cadence, a.lastIn.hrValid ? 1 : 0, a.lastIn.hrUsed,
                a.lastIn.powerFresh ? 1 : 0, o.failsafe ? 1 : 0, o.failsafeEntered ? 1 : 0, o.on ? 1 : 0, o.pct,
                static_cast<int>(o.dominant), static_cast<int>(o.effective), static_cast<int>(o.reason),
                static_cast<int>(o.power), a.sentOn ? 1 : 0, a.sentPct, a.commands, a.forcedOff ? 1 : 0);
  }
}

static std::vector<double> seg(std::initializer_list<std::pair<int, double>> parts) {
  std::vector<double> p;
  for (const auto& s : parts) p.insert(p.end(), static_cast<size_t>(s.first), s.second);
  return p;
}

static std::vector<double> block() { return seg({{60, 0}, {240, 250}, {300, 0}}); }

static std::vector<double> intervals3030() {
  std::vector<double> p = seg({{60, 0}});
  for (int i = 0; i < 10; i++) {
    p.insert(p.end(), 30, 1.4 * 250);
    p.insert(p.end(), 30, 0.4 * 250);
  }
  uint32_t lcg = 1;
  for (double& w : p) {
    lcg = lcg * 1664525u + 1013904223u;
    const double r = static_cast<double>(lcg >> 8) / 16777216.0;
    w *= 1.0 + (r * 2.0 - 1.0) * 0.06;
  }
  return p;
}

enum class HrSrc { Model, Missing, Low };

static std::vector<Row> ride(FanMode mode, const std::vector<double>& p, HrSrc src, int staleFrom = -1,
                             int cadenceUntil = 0, uint16_t minHr = 110, uint16_t maxHr = 170, int8_t cooldown = 0) {
  std::vector<Row> rows;
  HrModel model;
  for (int t = 0; t < static_cast<int>(p.size()); t++) {
    Row r;
    r.s.mode = mode;
    r.s.minHr = minHr;
    r.s.maxHr = maxHr;
    r.s.cooldown = cooldown;
    const int m = model.step(p[t]);
    r.hr = src == HrSrc::Model ? m : (src == HrSrc::Low ? 100 : kNoHr);
    r.sample = staleFrom < 0 || t < staleFrom;
    r.watts = static_cast<int>(std::lround(p[t]));
    r.cadence = t < cadenceUntil ? 80 : 0;
    rows.push_back(r);
  }
  return rows;
}

// Mid-ride events as in the firmware's phase-5 cases: steady FTP, HR model, maxHR 190.
static std::vector<Row> midRide(FanMode mode, int powerOffFrom, int powerOffTo, int hrOffFrom, int stopAt, int end) {
  std::vector<Row> rows;
  HrModel model;
  for (int t = 0; t < end; t++) {
    Row r;
    r.s.mode = mode;
    r.s.maxHr = 190;
    const double w = t < stopAt ? 250 : 0;
    const int hr = model.step(w);
    r.watts = static_cast<int>(w);
    r.sample = !(t >= powerOffFrom && t < powerOffTo);
    r.hr = t < hrOffFrom ? hr : kNoHr;
    rows.push_back(r);
  }
  return rows;
}

int main() {
  const int kNever = 1 << 30;
  const FanMode modes[] = {FanMode::Pure, FanMode::Smart, FanMode::Hybrid};
  const char* names[] = {"pure", "smart", "hybrid"};
  for (int m = 0; m < 3; m++) {
    run((std::string("block_model_") + names[m]).c_str(), ride(modes[m], block(), HrSrc::Model));
    run((std::string("intervals_model_") + names[m]).c_str(), ride(modes[m], intervals3030(), HrSrc::Model));
    run((std::string("hr_loss_") + names[m]).c_str(), midRide(modes[m], kNever, kNever, 600, 900, 1100));
  }
  run("block_low_hr_hybrid", ride(FanMode::Hybrid, block(), HrSrc::Low));
  run("block_no_hr_hybrid", ride(FanMode::Hybrid, block(), HrSrc::Missing));
  run("block_no_hr_stale_hybrid", ride(FanMode::Hybrid, block(), HrSrc::Missing, 300));
  run("block_no_hr_cadence_hybrid", ride(FanMode::Hybrid, block(), HrSrc::Missing, -1, 420));
  run("intervals_no_hr_hybrid", ride(FanMode::Hybrid, intervals3030(), HrSrc::Missing));
  run("span_too_small_hybrid", ride(FanMode::Hybrid, block(), HrSrc::Model, -1, 0, 140, 165));
  run("power_dropout_hybrid", midRide(FanMode::Hybrid, 600, 900, kNever, kNever, 1200));
  run("dismount_hybrid", midRide(FanMode::Hybrid, kNever, kNever, 900, 900, 1100));
  run("dismount_stale_hybrid", midRide(FanMode::Hybrid, 900, kNever, 900, 900, 1100));
  for (int c : {-2, -1, 1, 2}) {
    run((std::string("cooldown_") + std::to_string(c) + "_hybrid").c_str(),
        ride(FanMode::Hybrid, seg({{60, 0}, {240, 250}, {600, 0}}), HrSrc::Low, -1, 0, 110, 170, static_cast<int8_t>(c)));
  }
  for (int c : {-2, 2}) {
    run((std::string("cooldown_") + std::to_string(c) + "_smart").c_str(),
        ride(FanMode::Smart, seg({{60, 0}, {240, 250}, {600, 0}}), HrSrc::Model, -1, 0, 110, 170, static_cast<int8_t>(c)));
  }
  {
    // Hybrid without a power source: runs as Smart.
    std::vector<Row> rows = ride(FanMode::Hybrid, block(), HrSrc::Model);
    for (Row& r : rows) r.s.powerConfigured = false;
    run("no_power_source_hybrid", rows);
  }
  {
    // The rider moves the range (plus, plus, minus ×3) and the mode during a ride with intervals.
    std::vector<Row> rows = ride(FanMode::Smart, intervals3030(), HrSrc::Model);
    for (size_t t = 0; t < rows.size(); t++) {
      Row& r = rows[t];
      int shift = 0;
      if (t >= 200) shift -= 5;
      if (t >= 203) shift -= 5;
      if (t >= 400) shift += 15;
      r.s.minHr = static_cast<uint16_t>(r.s.minHr + shift);
      r.s.maxHr = static_cast<uint16_t>(r.s.maxHr + shift);
      r.s.mode = t < 150 ? FanMode::Pure : t < 300 ? FanMode::Smart : t < 500 ? FanMode::Hybrid : t < 560 ? FanMode::Pure : FanMode::Smart;
    }
    run("range_and_mode_changes", rows);
  }
  {
    // HR drops out for 20 s twice and comes back (Pure fail-safe with re-assert, then Smart).
    std::vector<Row> rows = ride(FanMode::Pure, seg({{600, 250}}), HrSrc::Model);
    for (size_t t = 0; t < rows.size(); t++) {
      if ((t >= 200 && t < 220) || (t >= 400 && t < 420)) rows[t].hr = kNoHr;
      if (t >= 300) rows[t].s.mode = FanMode::Smart;
    }
    run("hr_dropouts_pure_smart", rows);
  }
  {
    // Mode switched to Pure while Hybrid keeps the fans on from power alone (no HR).
    std::vector<Row> rows = ride(FanMode::Hybrid, seg({{300, 250}}), HrSrc::Missing);
    for (size_t t = 150; t < rows.size(); t++) rows[t].s.mode = FanMode::Pure;
    run("hybrid_no_hr_to_pure", rows);
  }
  return 0;
}
