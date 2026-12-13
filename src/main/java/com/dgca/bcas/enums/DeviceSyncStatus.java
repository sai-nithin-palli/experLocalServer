package com.dgca.bcas.enums;

public enum DeviceSyncStatus {
      PENDING(0),
      PUSHED(1),
      SUCCESS(2),
      FAILED(3);

      private final int value;

      DeviceSyncStatus(int value) { this.value = value; }

      public int getValue() { return value; }

      public static DeviceSyncStatus fromValue(int value) {
          for (DeviceSyncStatus s : values()) {
              if (s.value == value) return s;
          }
          throw new IllegalArgumentException("Unknown status value: " + value);
      }
}
