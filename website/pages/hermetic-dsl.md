---
title: Hermetic DSL
---

# Opt-In Hermetic DSL (`axiom-dsl`)

Axiomatic works on **existing Kotlin, Java, JUnit 4, JUnit 5, and Robolectric tests with zero code changes**. For new unit tests where you want deterministic clocks and zero-ByteBuddy interface fakes without mocking-framework startup overhead, `jvm/axiom-dsl` provides a lightweight opt-in DSL (`axiom-dsl` JAR).

## `@UnitProof` & `AxiomClock`

Annotate JUnit 5 tests with `@UnitProof` to register `AxiomProofExtension` and inject a controllable deterministic `AxiomClock`:

```kotlin
import dev.axiom.dsl.AxiomClock
import dev.axiom.dsl.UnitProof
import org.junit.jupiter.api.Assertions.assertEquals
import java.time.Duration

class RetryPolicyTest {

    @UnitProof
    fun backsOffDeterministically(clock: AxiomClock) {
        val start = clock.instant()
        clock.advance(Duration.ofSeconds(30))
        assertEquals(30L, Duration.between(start, clock.instant()).seconds)
    }
}
```

## `AxiomFakes` (Zero-ByteBuddy Interface Fakes)

Mocking libraries like MockK and Mockito generate runtime proxy classes via ByteBuddy, adding seconds of startup overhead and generating synthetic classes that pollute classloading.

`AxiomFakes` creates fast, zero-dependency JDK `Proxy` fakes with call-recording and return stubbing:

```kotlin
interface WeatherApi {
    fun currentTempF(zip: String): Int
}

val fake = AxiomFakes.fake(WeatherApi::class.java)
    .on("currentTempF", 72)

val api: WeatherApi = fake.instance()
assertEquals(72, api.currentTempF("19103"))
assertEquals(1, fake.callCount("currentTempF"))
```

Because `AxiomFakes` uses standard `java.lang.reflect.Proxy` with no runtime bytecode generation, tests stay lightweight and avoid mocking-framework class-generation overhead.
