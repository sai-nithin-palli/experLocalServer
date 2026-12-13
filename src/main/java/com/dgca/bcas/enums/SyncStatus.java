package com.dgca.bcas.enums;

public enum SyncStatus {
      PENDING(0),
      SYNCED(1),
      FAILED(2);

      private final int value;

      SyncStatus(int value) { this.value = value; }

      public int getValue() { return value; }

      public static SyncStatus fromValue(int value) {
          for (SyncStatus s : values()) {
              if (s.value == value) return s;
          }
          throw new IllegalArgumentException("Unknown status value: " + value);
      }
}
