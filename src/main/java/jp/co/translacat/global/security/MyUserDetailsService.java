package jp.co.translacat.global.security;

import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
@RequiredArgsConstructor
public class MyUserDetailsService implements UserDetailsService {
    private final UserRepository userRepository;

    /** 이메일로 현재 활성 계정을 찾고 Spring Security 주체를 반환한다. 존재하지 않거나 비활성인 계정은 동일한 예외로 처리한다. */
    @Override
    public UserDetails loadUserByUsername(String email) throws UsernameNotFoundException {
        Optional<User> maybeUser = userRepository.findByEmail(email);
        if (maybeUser.isEmpty() || !maybeUser.get().isActiveAccount()) {
            throw new UsernameNotFoundException("User Not Found.");
        }

        // 계정이 활성임을 확인한 이후에 인증 객체를 만든다.
        return new UserPrincipal(maybeUser.get());
    }
}
