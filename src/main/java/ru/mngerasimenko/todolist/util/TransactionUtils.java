package ru.mngerasimenko.todolist.util;

import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Отсрочка побочных эффектов до фиксации транзакции.
 *
 * <p>Хелпер общий: ручная копия этой логики жила в каждом сервисе и расходилась с образцом
 * (в {@code TodoServiceImpl.updateTodo} она логировала {@code ex.toString()} без стектрейса
 * и молчала в ветке без транзакции). Сюда его переводят по одному месту, чтобы правила
 * срока не копировались заново.
 */
@Slf4j
public final class TransactionUtils {

    private TransactionUtils() {
    }

    /**
     * Откладывает побочный эффект до фиксации транзакции.
     *
     * <p>Причина: отправка помечена {@code @Async} и уходит в пул НЕМЕДЛЕННО, то есть до
     * коммита, а отозвать отправленный пуш/письмо нельзя. Достижимых драйверов отката как минимум три.
     * Первый — {@code @Version} у управляемой entity: UPDATE и проверка версии выполняются
     * на коммитном flush, то есть ПОСЛЕ отправки (ровно случай {@code markAsDone}: одновременный
     * тап по галочке двумя участниками штатен, проигравший получает 409 и откат). Второй —
     * обычный сбой самого коммита (таймаут, дедлок, обрыв соединения), он возможен везде.
     * Третий — любое исключение между регистрацией и коммитом, включая маппинг ответа ниже
     * по методу и откат транзакции ВЫЗЫВАЮЩЕГО, если метод позовут из другого
     * {@code @Transactional}. Список открытый: «мой сценарий сюда не попал» — не повод
     * отправлять инлайново.
     * А вот уникальный индекс {@code uq_todo_user_client_request_id} драйвером НЕ является:
     * у {@code Todo} стратегия {@code IDENTITY}, поэтому {@code save()} выполняет INSERT сразу
     * и 409 прилетает выше по методу, ещё до отправки.
     *
     * <p>Второй, более мягкий промах опаснее тем, что тише: получатель успевает перечитать
     * ДОкоммитный снимок, то есть остаётся с устаревшими данными, ради обновления которых пуш
     * и слался, — а второго пуша не будет.
     *
     * <p>{@code try/catch} обязателен: Spring зовёт {@code afterCommit} УЖЕ после коммита и
     * пробрасывает исключение вызывающему, оставляя транзакцию зафиксированной. Без перехвата
     * отказ постановки в пул (TaskRejectedException при shutdown) стал бы пятисоткой на
     * успешно применённой правке, и клиент повторил бы запрос. Второе назначение перехвата —
     * изоляция: {@code TransactionSynchronizationUtils.invokeAfterCommit} своего try/catch не
     * имеет, и упавший колбэк отменил бы все зарегистрированные после него. Изоляция ровно
     * до {@code RuntimeException}: {@code Error} проходит насквозь и колбэки после себя всё
     * же отменит — сознательно, ловить {@code Throwable} здесь смысла нет.
     *
     * @param tag метка для логов, она же различает источники сбоя
     */
    public static void runAfterCommit(String tag, Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        action.run();
                    } catch (RuntimeException ex) {
                        // Со стектрейсом, а не ex.toString(): здесь ловится обёртка
                        // (TaskRejectedException и подобные), и весь смысл — в её причине.
                        log.warn("[{}] afterCommit failed", tag, ex);
                    }
                }
            });
        } else {
            // Без активной TX (теоретически — если кто-то позовёт метод вне @Transactional):
            // эффект применяем сразу, в этом же потоке. Это единственная ветка, возвращающая
            // ДОкоммитную семантику отправки, поэтому она WARN, а не DEBUG: в production-профиле
            // пакет прибит к INFO (logback-spring.xml), и DEBUG-трипвайр был бы виден только
            // на машине разработчика — то есть ровно там, где он не нужен.
            log.warn("[{}] активной транзакции нет, выполняем сразу — отправка идёт ДО коммита", tag);
            try {
                action.run();
            } catch (RuntimeException ex) {
                log.warn("[{}] inline run failed", tag, ex);
            }
        }
    }
}
