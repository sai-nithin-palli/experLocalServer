package com.dgca.bcas.enums;

public enum StorageType {
      INLINE(1),
      EXTERNAL(2);

      private final int value;

      StorageType(int value) { this.value = value; }

      public int getValue() { return value; }

      public static StorageType fromValue(int value) {
          for (StorageType s : values()) {
              if (s.value == value) return s;
          }
          throw new IllegalArgumentException("Unknown status value: " + value);
      }
}
