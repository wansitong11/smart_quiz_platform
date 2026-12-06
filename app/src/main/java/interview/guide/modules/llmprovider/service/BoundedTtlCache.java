package interview.guide.modules.llmprovider.service;

import java.time.Clock;
import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 有界 LRU + 空闲过期缓存，用于用户自配模型的动态客户端，防止长期运行后客户端无限增长。
 *
 * <p>按访问顺序淘汰：超过容量淘汰最久未访问的条目；空闲超过 TTL 的条目在下次访问时清理。
 * 时钟可注入，便于单测验证过期。
 */
final class BoundedTtlCache<K, V> {

  private record Entry<V>(V value, long lastAccessMillis) {
  }

  private final int maxSize;
  private final long ttlMillis;
  private final Clock clock;
  private final LinkedHashMap<K, Entry<V>> entries = new LinkedHashMap<>(16, 0.75f, true);

  BoundedTtlCache(int maxSize, Duration ttl, Clock clock) {
    this.maxSize = maxSize;
    this.ttlMillis = ttl.toMillis();
    this.clock = clock;
  }

  /** 命中则刷新访问时间；未命中或已过期则调用 loader 构建并放入。 */
  synchronized V get(K key, Supplier<V> loader) {
    long now = clock.millis();
    evictExpired(now);
    Entry<V> hit = entries.get(key);
    if (hit != null) {
      entries.put(key, new Entry<>(hit.value(), now));
      return hit.value();
    }
    V created = loader.get();
    entries.put(key, new Entry<>(created, now));
    while (entries.size() > maxSize) {
      Iterator<K> eldest = entries.keySet().iterator();
      eldest.next();
      eldest.remove();
    }
    return created;
  }

  synchronized int size() {
    evictExpired(clock.millis());
    return entries.size();
  }

  synchronized boolean containsKey(K key) {
    evictExpired(clock.millis());
    return entries.containsKey(key);
  }

  synchronized void clear() {
    entries.clear();
  }

  /** 访问顺序下队首是最久未访问的，遇到未过期条目即可停止。 */
  private void evictExpired(long now) {
    Iterator<Map.Entry<K, Entry<V>>> it = entries.entrySet().iterator();
    while (it.hasNext()) {
      if (now - it.next().getValue().lastAccessMillis() >= ttlMillis) {
        it.remove();
      } else {
        break;
      }
    }
  }
}
