package interview.guide.modules.resume.service;

import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.port.PaperQueryPort;
import interview.guide.modules.resume.repository.ResumeRepository;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class PaperQueryAdapter implements PaperQueryPort {
  private final ResumeRepository repository;

  @Override
  public Optional<PracticePaperEntity> findById(Long id) {
    return repository.findById(id);
  }
}
