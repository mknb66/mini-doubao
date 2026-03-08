package com.minidoubao.service;

import com.minidoubao.entity.SysUser;
import com.minidoubao.mapper.SysUserMapper;
import com.minidoubao.util.JwtUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * 认证：邮箱验证码注册 + 邮箱密码登录 + 找回密码
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    private static final long EMAIL_CODE_TTL_MINUTES = 5;
    private static final long EMAIL_SEND_COOLDOWN_SECONDS = 30;
    private static final int EMAIL_DAILY_LIMIT = 20;
    private static final int IP_DAILY_LIMIT = 60;

    private final SysUserMapper sysUserMapper;
    private final SysConfigService sysConfigService;
    private final JwtUtil jwtUtil;
    private final PasswordEncoder passwordEncoder;
    private final StringRedisTemplate stringRedisTemplate;
    private final JavaMailSender javaMailSender;

    @Value("${spring.mail.username:}")
    private String mailFrom;

    @Transactional(rollbackFor = Exception.class)
    public LoginResult registerByEmailCode(String email, String emailCode, String password, String username) {
        validateEmail(email);
        validateEmailCode(emailCode);
        if (password == null || password.length() < 6) {
            throw new IllegalArgumentException("密码至少 6 位");
        }
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("请设置用户名");
        }

        email = email.trim().toLowerCase();
        username = username.trim();
        verifyEmailCode(email, emailCode.trim(), "register");

        SysUser exist = findByEmail(email);
        if (exist != null) {
            throw new IllegalArgumentException("该邮箱已注册，请直接登录");
        }

        long count = sysUserMapper.selectCount(null);
        SysUser user = new SysUser();
        user.setEmail(email);
        user.setPassword(passwordEncoder.encode(password));
        user.setUsername(username);
        user.setRole(count == 0 ? "ADMIN" : "USER");
        user.setStatus(1);
        user.setTokenBalance((long) sysConfigService.getInitTokens());
        user.setImageBalance(sysConfigService.getInitImages());
        user.setTotalTokenSpent(0L);
        user.setTotalImageSpent(0);
        sysUserMapper.insert(user);

        clearEmailCode(email, "register");
        return buildResult(user);
    }

    @Transactional(rollbackFor = Exception.class)
    public LoginResult loginByEmail(String email, String password) {
        validateEmail(email);
        if (!StringUtils.hasText(password)) {
            throw new IllegalArgumentException("请输入密码");
        }

        email = email.trim().toLowerCase();
        SysUser user = findByEmail(email);
        if (user == null) {
            throw new IllegalArgumentException("邮箱未注册，请先注册");
        }
        if (user.getStatus() != null && user.getStatus() == 0) {
            throw new IllegalArgumentException("账号已封禁，请联系管理员");
        }
        if (!StringUtils.hasText(user.getPassword()) || !passwordEncoder.matches(password, user.getPassword())) {
            throw new IllegalArgumentException("密码错误");
        }

        return buildResult(user);
    }

    @Transactional(rollbackFor = Exception.class)
    public void resetPasswordByEmailCode(String email, String emailCode, String newPassword) {
        validateEmail(email);
        validateEmailCode(emailCode);
        if (newPassword == null || newPassword.length() < 6) {
            throw new IllegalArgumentException("新密码至少 6 位");
        }

        email = email.trim().toLowerCase();
        SysUser user = findByEmail(email);
        if (user == null) {
            throw new IllegalArgumentException("邮箱未注册");
        }
        if (user.getStatus() != null && user.getStatus() == 0) {
            throw new IllegalArgumentException("账号已封禁，请联系管理员");
        }

        verifyEmailCode(email, emailCode.trim(), "reset");
        user.setPassword(passwordEncoder.encode(newPassword));
        sysUserMapper.updateById(user);
        clearEmailCode(email, "reset");
    }

    public String sendRegisterEmailCode(String email, String clientIp) {
        validateEmail(email);
        email = email.trim().toLowerCase();

        SysUser exist = findByEmail(email);
        if (exist != null) {
            throw new IllegalArgumentException("该邮箱已注册，请直接登录");
        }

        return sendEmailCode(email, clientIp, "register", "注册验证码", "你正在注册 Mini-Doubao，验证码：");
    }

    public String sendResetEmailCode(String email, String clientIp) {
        validateEmail(email);
        email = email.trim().toLowerCase();

        SysUser exist = findByEmail(email);
        if (exist == null) {
            throw new IllegalArgumentException("邮箱未注册");
        }

        return sendEmailCode(email, clientIp, "reset", "重置密码验证码", "你正在重置 Mini-Doubao 登录密码，验证码：");
    }

    private String sendEmailCode(String email, String clientIp, String purpose, String subject, String textPrefix) {
        checkThrottle(email, clientIp, purpose);

        String code = String.format("%06d", new Random().nextInt(1_000_000));
        stringRedisTemplate.opsForValue().set(emailCodeKey(email, purpose), code, EMAIL_CODE_TTL_MINUTES, TimeUnit.MINUTES);
        stringRedisTemplate.opsForValue().set(emailCooldownKey(email, purpose), "1", EMAIL_SEND_COOLDOWN_SECONDS, TimeUnit.SECONDS);
        if (StringUtils.hasText(clientIp)) {
            stringRedisTemplate.opsForValue().set(ipCooldownKey(clientIp, purpose), "1", EMAIL_SEND_COOLDOWN_SECONDS, TimeUnit.SECONDS);
        }

        try {
            SimpleMailMessage msg = new SimpleMailMessage();
            if (StringUtils.hasText(mailFrom)) {
                msg.setFrom(mailFrom.trim());
            }
            msg.setTo(email);
            msg.setSubject("Mini-Doubao " + subject);
            msg.setText(textPrefix + code + "，5分钟内有效。");
            javaMailSender.send(msg);
        } catch (Exception e) {
            log.error("[email-code] 发送失败: purpose={}, to={}, from={}, err={}",
                    purpose, email, mailFrom, e.getMessage(), e);
            throw new IllegalArgumentException("邮件发送失败，请检查邮箱服务配置（详情见后端日志）");
        }
        return code;
    }

    private void checkThrottle(String email, String clientIp, String purpose) {
        if (StringUtils.hasText(stringRedisTemplate.opsForValue().get(emailCooldownKey(email, purpose)))) {
            throw new IllegalArgumentException("验证码发送过于频繁，请稍后再试");
        }
        if (StringUtils.hasText(clientIp)
                && StringUtils.hasText(stringRedisTemplate.opsForValue().get(ipCooldownKey(clientIp, purpose)))) {
            throw new IllegalArgumentException("请求过于频繁，请稍后再试");
        }

        String day = LocalDate.now().toString();
        String emailDailyKey = "auth:email:daily:" + purpose + ":" + day + ":" + email;
        Long emailCount = stringRedisTemplate.opsForValue().increment(emailDailyKey);
        if (emailCount != null && emailCount == 1) {
            stringRedisTemplate.expire(emailDailyKey, 2, TimeUnit.DAYS);
        }
        if (emailCount != null && emailCount > EMAIL_DAILY_LIMIT) {
            throw new IllegalArgumentException("该邮箱今日验证码请求次数过多，请明天再试");
        }

        if (StringUtils.hasText(clientIp)) {
            String ipDailyKey = "auth:ip:daily:" + purpose + ":" + day + ":" + clientIp;
            Long ipCount = stringRedisTemplate.opsForValue().increment(ipDailyKey);
            if (ipCount != null && ipCount == 1) {
                stringRedisTemplate.expire(ipDailyKey, 2, TimeUnit.DAYS);
            }
            if (ipCount != null && ipCount > IP_DAILY_LIMIT) {
                throw new IllegalArgumentException("该IP今日请求次数过多，请明天再试");
            }
        }
    }

    private void verifyEmailCode(String email, String emailCode, String purpose) {
        String cached = stringRedisTemplate.opsForValue().get(emailCodeKey(email, purpose));
        if (!StringUtils.hasText(cached)) {
            throw new IllegalArgumentException("验证码已过期，请重新获取");
        }
        if (!cached.equals(emailCode)) {
            throw new IllegalArgumentException("验证码错误");
        }
    }

    private void clearEmailCode(String email, String purpose) {
        stringRedisTemplate.delete(emailCodeKey(email, purpose));
    }

    private String emailCodeKey(String email, String purpose) { return "auth:email:" + purpose + ":code:" + email; }
    private String emailCooldownKey(String email, String purpose) { return "auth:email:" + purpose + ":cooldown:" + email; }
    private String ipCooldownKey(String ip, String purpose) { return "auth:ip:" + purpose + ":cooldown:" + ip; }

    private SysUser findByEmail(String email) {
        return sysUserMapper.selectOne(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SysUser>()
                        .eq(SysUser::getEmail, email));
    }

    private static void validateEmail(String email) {
        if (!StringUtils.hasText(email)) throw new IllegalArgumentException("邮箱不能为空");
        String e = email.trim();
        if (!e.matches("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")) {
            throw new IllegalArgumentException("请输入合法邮箱");
        }
    }

    private static void validateEmailCode(String code) {
        if (!StringUtils.hasText(code) || !code.trim().matches("^\\d{4,6}$")) {
            throw new IllegalArgumentException("验证码格式不正确");
        }
    }

    private LoginResult buildResult(SysUser user) {
        return new LoginResult(jwtUtil.createToken(user.getId()), toVo(user));
    }

    public static UserVo toVo(SysUser u) {
        UserVo vo = new UserVo();
        vo.setId(u.getId());
        vo.setEmail(u.getEmail());
        vo.setPhone(u.getPhone());
        vo.setUsername(u.getUsername());
        vo.setAvatar(u.getAvatar());
        vo.setRole(u.getRole());
        vo.setTokenBalance(u.getTokenBalance());
        vo.setImageBalance(u.getImageBalance());
        return vo;
    }

    public SysUser getById(Long userId) {
        return sysUserMapper.selectById(userId);
    }

    public static class LoginResult {
        private String token;
        private UserVo user;
        public LoginResult(String token, UserVo user) { this.token = token; this.user = user; }
        public String getToken() { return token; }
        public void setToken(String token) { this.token = token; }
        public UserVo getUser() { return user; }
        public void setUser(UserVo user) { this.user = user; }
    }

    public static class UserVo {
        private Long id;
        private String email;
        private String phone;
        private String username;
        private String avatar;
        private String role;
        private Long tokenBalance;
        private Integer imageBalance;
        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getEmail() { return email; }
        public void setEmail(String email) { this.email = email; }
        public String getPhone() { return phone; }
        public void setPhone(String phone) { this.phone = phone; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getAvatar() { return avatar; }
        public void setAvatar(String avatar) { this.avatar = avatar; }
        public String getRole() { return role; }
        public void setRole(String role) { this.role = role; }
        public Long getTokenBalance() { return tokenBalance; }
        public void setTokenBalance(Long tokenBalance) { this.tokenBalance = tokenBalance; }
        public Integer getImageBalance() { return imageBalance; }
        public void setImageBalance(Integer imageBalance) { this.imageBalance = imageBalance; }
    }
}
