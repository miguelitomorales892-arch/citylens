package com.citylens.messaging;

public interface EventPublisher {
  void publish(BusinessEvent event);
}
