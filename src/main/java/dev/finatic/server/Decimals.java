package dev.finatic.server;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import java.io.IOException;
import java.math.BigDecimal;

/**
 * Amounts for order bodies (decimal rule, COV15-04). Order inputs take a {@link BigDecimal}, a decimal string or,
 * for compatibility, a native {@code double}/{@code float}. A float is converted with its shortest round-trip
 * digits ({@code 0.1} becomes {@code 0.1}, never {@code 0.1000000000000000055511...}) and sent as an exact JSON
 * number; {@code NaN} and infinities are rejected.
 */
public final class Decimals {
  private Decimals() {}

  /** A double as its shortest round-trip decimal ({@code 0.1 -> 0.1}); rejects NaN and infinity. */
  public static BigDecimal of(double value) {
    if (Double.isNaN(value) || Double.isInfinite(value)) {
      throw new IllegalArgumentException("not a finite decimal amount: " + value);
    }
    return normalize(new BigDecimal(Double.toString(value)));
  }

  /** A float as its shortest round-trip decimal; rejects NaN and infinity. */
  public static BigDecimal of(float value) {
    if (Float.isNaN(value) || Float.isInfinite(value)) {
      throw new IllegalArgumentException("not a finite decimal amount: " + value);
    }
    return normalize(new BigDecimal(Float.toString(value)));
  }

  /** A decimal string, exactly (never through a double). */
  public static BigDecimal of(String value) {
    return new BigDecimal(value.trim());
  }

  /** The amount unchanged. */
  public static BigDecimal of(BigDecimal value) {
    return value;
  }

  private static BigDecimal normalize(BigDecimal v) {
    return v.signum() == 0 ? BigDecimal.ZERO : v.stripTrailingZeros();
  }

  /** Jackson module: a raw Double/Float in an untyped body is written as shortest digits, plain notation. */
  static SimpleModule module() {
    SimpleModule m = new SimpleModule("finatic-decimals");
    m.addSerializer(Double.class, new Ser<>(Double.class));
    m.addSerializer(Double.TYPE, new Ser<>(Double.class));
    m.addSerializer(Float.class, new Ser<>(Float.class));
    m.addSerializer(Float.TYPE, new Ser<>(Float.class));
    return m;
  }

  private static final class Ser<T extends Number> extends StdSerializer<T> {
    Ser(Class<T> type) {
      super(type);
    }

    @Override
    public void serialize(T value, JsonGenerator gen, SerializerProvider provider) throws IOException {
      try {
        BigDecimal d = value instanceof Float f ? of(f.floatValue()) : of(value.doubleValue());
        gen.writeNumber(d.toPlainString());
      } catch (IllegalArgumentException e) {
        throw new com.fasterxml.jackson.databind.JsonMappingException(gen, e.getMessage());
      }
    }
  }
}
