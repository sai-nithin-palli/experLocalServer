package com.dgca.bcas.enums;

public enum ProcessingStatus {
      RECEIVED(1),
      PROCESSING(2),
      PROCESSED(3),
      FAILED(4);

      private final int value;

      ProcessingStatus(int value) { this.value = value; }

      public int getValue() { return value; }

      public static ProcessingStatus fromValue(int value) {
          for (ProcessingStatus s : values()) {
              if (s.value == value) return s;
          }
          throw new IllegalArgumentException("Unknown status value: " + value);
      }
}
