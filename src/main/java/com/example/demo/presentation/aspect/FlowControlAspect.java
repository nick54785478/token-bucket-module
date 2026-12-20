package com.example.demo.presentation.aspect;

import com.example.demo.application.annotation.FlowControl;
import com.example.demo.application.annotation.FlowControl.OverflowStrategy;
import com.example.demo.application.port.out.PayloadSerializerPort;
import com.example.demo.application.port.out.RequestQueueManagerPort;
import com.example.demo.application.port.out.TokenBucketManagerPort;
import com.example.demo.application.shared.command.CreateQueuedRequestCommand;
import com.example.demo.application.shared.dto.FlowControlRuntimeSettings;
import com.example.demo.application.shared.exception.FlowControlRejectedException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.stereotype.Component;

/**
 * 宣告式令牌桶流量控制攔截切面（Presentation Layer - Spring AOP Driving Adapter）
 *
 * <p>
 * 負責攔截所有標註 {@link FlowControl} 的 Spring Bean 方法（掛於 Controller／Service 即為對內限流，
 * 掛於 Outbound Service／Adapter 即為對外限流），整體執行流程如下：
 * </p>
 * <ol>
 * <li>檢查總開關 {@code flow-control.enabled}，關閉時直接透傳放行。</li>
 * <li>呼叫 {@link TokenBucketManagerPort#acquireToken(String)} 以資料庫原子更新嘗試扣減 1 個 Token。</li>
 * <li><strong>取得 Token</strong>：放行原方法；若執行過程拋出例外且 {@code refundOnException = true}，
 * 則原子回補 1 個 Token 並原樣重新拋出例外（絕不吞錯）。</li>
 * <li><strong>Token 不足</strong>：
 *   <ul>
 *   <li>{@link OverflowStrategy#REJECT}：立即拋出 {@link FlowControlRejectedException}（對應 HTTP 429）。</li>
 *   <li>{@link OverflowStrategy#QUEUE}：將方法參數序列化為 JSON 寫入 {@code queued_request}（狀態 {@code PENDING}），
 *   並直接回傳 {@code null} 中止原方法執行，待後續 Pull 排程依配額消化。</li>
 *   </ul>
 * </li>
 * </ol>
 *
 * <p>
 * <strong>維運注意事項</strong>：
 * </p>
 * <ul>
 * <li>本切面基於 Spring AOP Proxy 運作，同類別內部的「自我呼叫（self-invocation）」或 {@code private} 方法不會觸發攔截。</li>
 * <li>採 {@link OverflowStrategy#QUEUE} 時，因入隊後會中止原方法並回傳 {@code null}，目標方法不可宣告為基本型別回傳值（如 {@code int}、{@code boolean}），建議使用 {@code void} 或包裝／物件型別。</li>
 * <li>架構依賴嚴格向內：本類僅依賴 {@code application} 層合約與工具類，不直接接觸 JPA Entity 或 {@code config} 設定類。</li>
 * </ul>
 */
@Slf4j
@Aspect
@Component
@RequiredArgsConstructor
public class FlowControlAspect {

    /**
     * 請求佇列管理 Outbound Port，用於 Token 不足時將請求命令持久化寫入佇列
     */
    private final RequestQueueManagerPort requestQueueManagerPort;

    /**
     * 令牌桶管理 Outbound Port，用於原子扣減 Token 與異常發生時回補 Token
     */
    private final TokenBucketManagerPort tokenBucketManagerPort;

    /**
     * 執行期設定載體，提供模組總開關判斷（避免直接依賴 {@code config} 層）
     */
    private final FlowControlRuntimeSettings runtimeSettings;

    /**
     * 請求負載序列化 Outbound Port，將目標方法參數轉換為序列化字串存入佇列
     */
    private final PayloadSerializerPort payloadSerializerPort;

    /**
     * 環繞通知（Around Advice）：攔截所有標註 {@link FlowControl} 註解的方法並套用令牌桶限流控制。
     *
     * @param joinPoint   AspectJ 切入點上下文，提供目標方法簽章、傳入參數與放行執行能力
     * @param flowControl 目標方法上標註的 {@link FlowControl} 註解實例
     * @return 放行時回傳原方法執行結果；採 {@link OverflowStrategy#QUEUE} 且未取得 Token 時回傳 {@code null}
     * @throws FlowControlRejectedException 當採 {@link OverflowStrategy#REJECT} 策略且 Token 不足時拋出
     * @throws IllegalStateException        當採 {@link OverflowStrategy#QUEUE} 策略但目標方法回傳基本型別，或參數 JSON 序列化失敗時拋出
     * @throws Throwable                    原目標方法執行過程拋出的原始例外
     */
    @Around("@annotation(flowControl)")
    public Object handle(ProceedingJoinPoint joinPoint, FlowControl flowControl) throws Throwable {
        // 1. 模組總開關保護：關閉時完全透傳，不影響既有業務流程
        if (!runtimeSettings.enabled()) {
            return joinPoint.proceed();
        }

        String bucketName = flowControl.bucket();
        String methodName = joinPoint.getSignature().getName();

        // 2. 以資料庫原子條件更新嘗試扣減 1 個 Token（多節點併發安全，不會超扣）
        boolean acquired = tokenBucketManagerPort.acquireToken(bucketName);

        // 3. 成功取得 Token：放行執行原方法，並視設定於異常時自動回補
        if (acquired) {
            log.debug("[FlowControlAspect] 取得 Token 放行 bucket={}, method={}", bucketName, methodName);
            try {
                return joinPoint.proceed();
            } catch (Throwable ex) {
                if (flowControl.refundOnException()) {
                    // 退還本次預扣的 1 個 Token（上限受 capacity 保護，且不變更定時補發時間點）
                    tokenBucketManagerPort.restoreTokens(bucketName, 1);
                    log.warn("[FlowControlAspect] 目標方法執行例外，已回補 1 個 Token，bucket={}, method={}",
                            bucketName, methodName);
                }
                // 原樣拋出例外交由呼叫端或統一例外處理器處理，避免誤判成功
                throw ex;
            }
        }

        // 4. Token 不足且採快速拒絕策略：直接拋出 429 對應例外，不寫入佇列
        if (flowControl.overflowStrategy() == OverflowStrategy.REJECT) {
            log.warn("[FlowControlAspect] Token 不足，依 REJECT 策略拒絕請求 bucket={}, method={}",
                    bucketName, methodName);
            throw new FlowControlRejectedException(bucketName, "系統流量已達上限，請稍後再試（bucket: " + bucketName + "）");
        }

        // 5. Token 不足且採排隊策略：先檢核回傳型別，避免回傳 null 時觸發 Java 自動拆箱 NPE
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Class<?> returnType = signature.getReturnType();
        if (returnType.isPrimitive() && returnType != void.class) {
            throw new IllegalStateException(
                    "@FlowControl(overflowStrategy = QUEUE) 不支援基本回傳型別方法: " + methodName);
        }

        // 6. 將請求序列化寫入佇列後直接返回 null，嚴格中止原方法立即執行
        enqueueRequest(joinPoint, flowControl, methodName);
        log.info("[FlowControlAspect] Token 不足，請求已寫入佇列並中止立即執行 bucket={}, method={}",
                bucketName, methodName);
        return null;
    }

    /**
     * 將被攔截方法的參數與中繼資訊封裝為 {@link CreateQueuedRequestCommand} 並寫入請求佇列。
     *
     * <p>
     * 參數序列化規則：
     * </p>
     * <ul>
     * <li><strong>0 個參數</strong>：{@code classType = java.lang.Void}、{@code content = "{}"}。</li>
     * <li><strong>1 個參數</strong>：{@code classType = 參數實際類別 FQCN}、{@code content = 單一物件 JSON}（最常見，方便 Pull 端直接反序列化）。</li>
     * <li><strong>多個參數</strong>：{@code classType = [Ljava.lang.Object;}、{@code content = 參數陣列 JSON}。</li>
     * </ul>
     *
     * @param joinPoint   切入點上下文（用於擷取傳入參數陣列）
     * @param flowControl 方法上的 {@link FlowControl} 註解設定
     * @param methodName  被攔截之目標方法名稱（當註解未指定 {@code type} 時作為預設事件類型）
     */
    private void enqueueRequest(ProceedingJoinPoint joinPoint, FlowControl flowControl, String methodName) {
        Object[] args = joinPoint.getArgs();
        String classType;
        String content;

        if (args == null || args.length == 0) {
            classType = Void.class.getName();
            content = "{}";
        } else if (args.length == 1) {
            Object payload = args[0];
            classType = payload == null ? Object.class.getName() : payload.getClass().getName();
            content = payloadSerializerPort.serialize(payload);
        } else {
            classType = Object[].class.getName();
            content = payloadSerializerPort.serialize(args);
        }

        // 若註解未明確填寫 system / type，分別退回採用 bucket 名稱與目標方法名稱
        String system = flowControl.system().isBlank() ? flowControl.bucket() : flowControl.system();
        String type = flowControl.type().isBlank() ? methodName : flowControl.type();

        CreateQueuedRequestCommand createCommand = CreateQueuedRequestCommand.builder()
                .bucketName(flowControl.bucket())
                .system(system)
                .type(type)
                .classType(classType)
                .content(content)
                .maxRetries(flowControl.maxRetries())
                .build();

        requestQueueManagerPort.enqueueRequest(createCommand);
    }
}
