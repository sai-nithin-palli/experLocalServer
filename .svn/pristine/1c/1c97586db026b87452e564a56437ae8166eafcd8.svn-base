package com.dgca.bcas.enums;

public enum SyncType {
      SINGLE(1),
      BULK(2);

      private final int value;

      SyncType(int value) { this.value = value; }

      public int getValue() { return value; }

      public static SyncType fromValue(int value) {
          for (SyncType s : values()) {
              if (s.value == value) return s;
          }
          throw new IllegalArgumentException("Unknown status value: " + value);
      }
}
