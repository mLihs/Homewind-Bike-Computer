# Golden traces for the fan logic port

`gen_fan_golden.cpp` builds against the Homewind firmware's `src/core/FanBlend.h` and writes `app/src/test/resources/light/fan_golden.txt`: per scenario and second the inputs, the `FanBlend` output and the fan command state. `FanGoldenTest` replays the file on the Kotlin port (`light/logic`), which must give the same result for every row.

```bash
c++ -std=c++17 -Wall -Wextra -Werror -I<Homewind>/src/core gen_fan_golden.cpp -o /tmp/gen_fan_golden
/tmp/gen_fan_golden > ../../app/src/test/resources/light/fan_golden.txt
```

Regenerate when `FanBlend.h` or the command stage of `FanHRAdapter.cpp` changes in the firmware, then port the change to Kotlin until the test is green again. The file in the repository was generated from Homewind 3.0.10 (`a9da9bf`).

What the traces prove: `FanBlend` is the firmware's own header, compiled unchanged, so for the control law this is parity with the firmware. The command stage in the generator (`HostAdapter`) is a hand transcription of `FanHRAdapter.cpp` (`loop`, `updateGlobalTarget`, `applyControl`, `sendTargets`, `blendLoop`) with the fan bus replaced by one fan that acknowledges at once; `FanHRAdapter.cpp` needs Arduino and is not compiled here. For the command stage the traces only show that the Kotlin port agrees with that transcription. Row -1 of every scenario is a loop without sensors, as the firmware's first loops are.
